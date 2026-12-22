import copy
import json
from datetime import UTC, datetime
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock

import pytest
from pydantic import ValidationError

from billing_service.policy.models import parse_policy
from billing_service.settlement.consumer import UsageConsumer
from billing_service.settlement.models import UsageRecorded, payer_for, unknown_fields, weighted_tokens

ROOT = Path(__file__).parents[1]
FIXTURES = ROOT.parent / "contracts/fixtures/usage_recorded"


@pytest.fixture
def policy():
    return parse_policy((ROOT / "config/billing.yaml").read_text())


@pytest.mark.parametrize("path", sorted(FIXTURES.glob("*.json")), ids=lambda path: path.stem)
def test_p5_receiver_contract(path, policy):
    payload = json.loads(path.read_text())
    event = UsageRecorded.model_validate(payload)
    assert unknown_fields(payload) == []
    kind, payer = payer_for(event, policy)
    if event.status == "FAILED":
        assert (kind, payer) == ("PLATFORM_LOSS", "PLATFORM")
    else:
        assert (kind, payer) == ("SETTLE", "CUSTOMER")
    assert weighted_tokens(event.totals, policy.weights) == sum(payload["totals"].values())


@pytest.mark.parametrize(
    "change",
    [
        {"schemaVersion": True},
        {"schemaVersion": 2},
        {"status": "SUCCESS"},
        {"startedAt": "2026-11-14T12:59:50"},
        {"userId": "bad"},
        {"totals": {"inputCacheHit": -1, "inputCacheMiss": 0, "output": 1, "reasoning": 0}},
        {"totals": {"inputCacheHit": "1", "inputCacheMiss": 0, "output": 1, "reasoning": 0}},
    ],
)
def test_bad_events_rejected(change):
    payload = json.loads((FIXTURES / "succeeded.json").read_text())
    with pytest.raises(ValidationError):
        UsageRecorded.model_validate(payload | change)


def test_forward_compatible_event_is_logged_and_unknown_reason_is_platform_funded(policy):
    payload = json.loads((FIXTURES / "succeeded.json").read_text())
    payload.update(futureField=1, terminationReason="FUTURE_REASON")
    payload["steps"][0]["futureField"] = True
    assert unknown_fields(payload) == ["futureField", "steps.0.futureField"]
    assert payer_for(UsageRecorded.model_validate(payload), policy) == ("PLATFORM_LOSS", "PLATFORM")


def test_weighting_rounds_once_and_platform_takes_priority(policy):
    event = UsageRecorded.model_validate(json.loads((FIXTURES / "failed.json").read_text()))
    assert payer_for(event, policy)[1] == "PLATFORM"
    weights = policy.weights.model_copy(
        update={"input_cache_hit": 0.1, "input_cache_miss": 0.1, "output": 0.1, "reasoning": 0.1}
    )
    tokens = event.totals.model_copy(update=dict(inputCacheHit=1, inputCacheMiss=1, output=1, reasoning=1))
    assert weighted_tokens(tokens, weights) == 1


def message(payload):
    return SimpleNamespace(
        body=json.dumps(payload).encode(),
        headers={"x-trace-id": "test"},
        message_id="test",
        ack=AsyncMock(),
        nack=AsyncMock(),
        reject=AsyncMock(),
    )


@pytest.mark.asyncio
async def test_consumer_acks_only_after_durable_settlement():
    service = SimpleNamespace(process=AsyncMock())
    consumer = UsageConsumer("unused", service, Mock())
    msg = message(json.loads((FIXTURES / "succeeded.json").read_text()))
    await consumer.handle(msg)
    service.process.assert_awaited_once()
    msg.ack.assert_awaited_once()
    msg.nack.assert_not_awaited()


@pytest.mark.asyncio
async def test_consumer_rejects_poison_and_requeues_transient_failure(monkeypatch):
    monkeypatch.setattr("billing_service.settlement.consumer.asyncio.sleep", AsyncMock())
    service = SimpleNamespace(process=AsyncMock(side_effect=RuntimeError("storage unavailable")))
    consumer = UsageConsumer("unused", service, Mock())
    msg = message({"a": 1})
    await consumer.handle(msg)
    msg.nack.assert_awaited_once_with(requeue=True)
    msg.ack.assert_not_awaited()
    poison = message([])
    await consumer.handle(poison)
    poison.reject.assert_awaited_once_with(requeue=False)


def test_utc_ordering():
    payload = json.loads((FIXTURES / "succeeded.json").read_text())
    payload["finishedAt"] = datetime(2020, 1, 1, tzinfo=UTC)
    with pytest.raises(ValidationError):
        UsageRecorded.model_validate(copy.deepcopy(payload))
