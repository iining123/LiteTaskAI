import asyncio
import os
import time
from pathlib import Path
from unittest.mock import AsyncMock
from uuid import uuid4

import httpx
import pytest
import yaml

from billing_service.policy.loader import PolicyManager
from billing_service.policy.sources import NacosPolicySource

NACOS_URL = os.environ.get("BILLING_TEST_NACOS_URL")
pytestmark = [
    pytest.mark.integration,
    pytest.mark.skipif(not NACOS_URL, reason="Set BILLING_TEST_NACOS_URL for dedicated Nacos tests"),
]


class Events:
    def __init__(self):
        self.rows = []
        self.rejected = asyncio.Event()

    def record(self, **event):
        self.rows.append(event)
        if event["outcome"] == "REJECTED":
            self.rejected.set()


async def wait_for_version(manager, version):
    async with asyncio.timeout(10):
        while manager.current.version != version:
            await asyncio.sleep(0.05)


@pytest.mark.asyncio
async def test_real_nacos_policy_updates_invalid_retention_and_snapshot_restart(tmp_path):
    endpoint = str(NACOS_URL).rstrip("/")
    config_url = endpoint + "/nacos/v1/cs/configs"
    params = {"dataId": "billing.yaml", "group": "LITETASK"}
    document = yaml.safe_load((Path(__file__).parents[1] / "config" / "billing.yaml").read_text())
    run = uuid4().hex
    document["version"] = f"live-{run}-1"
    document["plans"]["free"]["AI_REQUEST"]["quota"] = 200000
    events = Events()
    versions = AsyncMock()
    snapshot = tmp_path / "policy.snapshot.yaml"
    manager = PolicyManager(NacosPolicySource(endpoint), snapshot, versions, events)
    offline = None
    recovered = None
    original = None
    async with httpx.AsyncClient(timeout=5) as http:
        previous = await http.get(config_url, params=params)
        assert previous.status_code in (200, 404)
        if previous.status_code == 200:
            original = previous.text

        async def publish(content):
            response = await http.post(config_url, data={**params, "content": content, "type": "yaml"})
            response.raise_for_status()
            assert response.text.strip() == "true"
            # Wait until reads reflect the published content before continuing.
            async with asyncio.timeout(10):
                while True:
                    current = await http.get(config_url, params=params)
                    if current.status_code != 404:
                        current.raise_for_status()
                        if current.text == content:
                            break
                    await asyncio.sleep(0.1)

        try:
            await publish(yaml.safe_dump(document, sort_keys=False))
            await manager.start()
            assert manager.current.version == f"live-{run}-1"
            assert manager.source._watching
            document["version"] = f"live-{run}-2"
            document["plans"]["free"]["AI_REQUEST"]["quota"] = 300000
            started = time.monotonic()
            await publish(yaml.safe_dump(document, sort_keys=False))
            await wait_for_version(manager, f"live-{run}-2")
            elapsed = time.monotonic() - started
            assert elapsed < 10
            assert manager.current.plans["free"]["AI_REQUEST"].quota == 300000
            validated_snapshot = snapshot.read_text()
            await publish("version: invalid\nplans: [\n")
            await asyncio.wait_for(events.rejected.wait(), timeout=10)
            assert manager.current.version == f"live-{run}-2"
            assert snapshot.read_text() == validated_snapshot
            document["version"] = f"live-{run}-3"
            document["plans"]["free"]["AI_REQUEST"]["quota"] = 400000
            await publish(yaml.safe_dump(document, sort_keys=False))
            await wait_for_version(manager, f"live-{run}-3")
            assert manager.current.plans["free"]["AI_REQUEST"].quota == 400000
            await manager.close()

            offline = PolicyManager(NacosPolicySource("http://127.0.0.1:1"), snapshot, versions, Events())
            await offline.start()
            assert offline.current.version == f"live-{run}-3"
            assert offline.current.plans["free"]["AI_REQUEST"].quota == 400000
            await offline.close()

            recovered = PolicyManager(NacosPolicySource(endpoint), snapshot, versions, Events())
            await recovered.start()
            assert recovered.current.version == f"live-{run}-3"
            document["version"] = f"live-{run}-4"
            await publish(yaml.safe_dump(document, sort_keys=False))
            await wait_for_version(recovered, f"live-{run}-4")
            assert versions.store.await_count >= 5
            print(f"Nacos valid quota update observed in {elapsed:.2f}s")
        finally:
            await manager.close()
            if offline is not None:
                await offline.close()
            if recovered is not None:
                await recovered.close()
            if original is not None:
                await publish(original)
            else:
                response = await http.delete(config_url, params=params)
                response.raise_for_status()
