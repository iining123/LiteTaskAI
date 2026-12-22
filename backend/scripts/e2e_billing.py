"""Baseline gateway -> request -> billing -> usage acceptance.

Run in an isolated integration workspace with no concurrent activity and default
token weights. No credentials or question contents are printed.
"""

import json
import os
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path
from uuid import uuid4
from zoneinfo import ZoneInfo

import httpx


def unwrap(response):
    response.raise_for_status()
    value = response.json()
    if isinstance(value, dict) and "code" in value and "data" in value:
        if value["code"] not in (0, 200):
            raise RuntimeError(f"API rejected request with code {value['code']}")
        return value["data"]
    return value


def total(tokens):
    return sum(tokens[k] for k in ("inputCacheHit", "inputCacheMiss", "output", "reasoning"))


def run():
    request_id = None
    base = os.getenv("BILLING_E2E_GATEWAY", "http://localhost:8080")
    workspace = os.environ["BILLING_E2E_WORKSPACE_ID"]
    project = os.environ["BILLING_E2E_PROJECT_ID"]
    with httpx.Client(base_url=base, headers={
        "Authorization": "Bearer " + os.environ["BILLING_E2E_TOKEN"],
    }, timeout=660) as client:
        try:
            overview_url = f"/api/v1/billing/workspaces/{workspace}/overview"
            before = unwrap(client.get(overview_url))
            timezone = before["period"]["timezone"]
            today = datetime.now(ZoneInfo(timezone)).date().isoformat()
            params = {"start": today, "end": today, "workspace_id": workspace, "scope": "me", "tz": timezone}
            summary_url = "/api/v1/ai/usage/summary"
            stats_before = unwrap(client.get(summary_url, params=params))
            done = None
            event, data = "", []
            with client.stream("POST", "/api/v1/ai/requests", json={
                "clientRequestId": str(uuid4()), "projectId": project,
                "message": "Summarise this project's current progress briefly.",
                "agentId": "progress",
            }) as stream:
                stream.raise_for_status()
                for line in stream.iter_lines():
                    if line.startswith("event:"):
                        event = line[6:].strip()
                    elif line.startswith("data:"):
                        data.append(line[5:].lstrip())
                    elif not line and data:
                        payload = json.loads("\n".join(data))
                        data = []
                        request_id = payload.get("requestId", request_id)
                        if event == "error":
                            raise RuntimeError(f"AI request failed with code {payload.get('code')}")
                        if event == "done":
                            done = payload
                            break
            if done is None or done["status"] not in {"SUCCEEDED", "PARTIAL"}:
                raise RuntimeError("No successful terminal event")
            tokens = total(done["tokens"])
            if tokens <= 0:
                raise RuntimeError("Expected positive metered model usage")
            deadline = time.monotonic() + 60
            while True:
                after = unwrap(client.get(overview_url))
                if after["period"]["key"] != before["period"]["key"]:
                    raise RuntimeError("Period changed during baseline test; rerun away from reset")
                charged = after["me"]["used"] - before["me"]["used"]
                if charged == tokens:
                    break
                if time.monotonic() >= deadline:
                    raise RuntimeError(f"Settlement mismatch: expected {tokens}, observed {charged}")
                time.sleep(1)
            quota = after["workspace"]
            if quota["available"] != quota["limit"] - quota["used"] - quota["held"]:
                raise RuntimeError("Overview balance invariant failed")
            stats_after = unwrap(client.get(summary_url, params=params))
            if total(stats_after["tokens"]) - total(stats_before["tokens"]) != tokens:
                raise RuntimeError("Usage summary does not match request tokens")
            print(f"PASS baseline billing chain requestId={request_id} tokens={tokens}")
        except Exception:
            trace = Path(__file__).with_name("trace_request.sh")
            if request_id and trace.exists():
                subprocess.run(["bash", str(trace), str(request_id)], check=False)
            elif request_id:
                print(f"P5 trace_request.sh unavailable; investigate requestId={request_id}", file=sys.stderr)
            raise


if __name__ == "__main__":
    try:
        run()
    except (RuntimeError, httpx.HTTPError, KeyError, ValueError, OSError) as error:
        print(f"FAIL billing baseline: {type(error).__name__}: {error}", file=sys.stderr)
        sys.exit(1)
