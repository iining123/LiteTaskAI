import asyncio
import json
import logging
from datetime import UTC, datetime, timedelta
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

import pytest

from billing_service.telemetry import EventRecorder, redact


def repository():
    return SimpleNamespace(insert=AsyncMock(), purge_before=AsyncMock())


@pytest.mark.asyncio
async def test_record_does_not_wait_for_database_and_close_flushes(caplog):
    repo = repository()
    gate = asyncio.Event()

    async def blocked_insert(event):
        await gate.wait()

    repo.insert.side_effect = blocked_insert
    recorder = EventRecorder(repo)
    request_id = uuid4()
    with caplog.at_level(logging.INFO, logger="billing_service.telemetry"):
        recorder.record("billing.policy_change", "OK", "trace-1", {"version": "v1"}, request_id=request_id)
        repo.insert.assert_not_awaited()
        logged = json.loads(caplog.records[0].message)
        assert logged["request_id"] == str(request_id)
        assert logged["detail"] == {"version": "v1"}
        await asyncio.sleep(0)
        repo.insert.assert_awaited_once()
        gate.set()
        await recorder.close()
    assert repo.insert.call_args.args[0]["occurred_at"].tzinfo is UTC


@pytest.mark.asyncio
async def test_database_failure_is_logged_once_without_retry(caplog):
    repo = repository()
    repo.insert.side_effect = RuntimeError("password=private-value")
    recorder = EventRecorder(repo)
    with caplog.at_level(logging.INFO, logger="billing_service.telemetry"):
        recorder.record("billing.permission_check", "DENY", "trace-2", {"httpStatus": 403})
        await recorder.close()
    repo.insert.assert_awaited_once()
    entries = [json.loads(record.message) for record in caplog.records]
    assert entries[0]["outcome"] == "DENY"
    assert entries[1]["event"] == "telemetry.write_failed"
    assert entries[1]["errorType"] == "RuntimeError"
    assert "private-value" not in caplog.text


@pytest.mark.asyncio
async def test_nested_credentials_and_user_text_never_reach_log_or_database(caplog):
    repo = repository()
    recorder = EventRecorder(repo)
    details = {
        "requestedTokens": 1000,
        "messagePreview": "private customer request",
        "nested": [{"api_key": "private-key", "headers": {"Authorization": "private-token"}}],
        "error": "Bearer confidential-token from https://user:password@example.com",
        "modelError": "key glpat-private123 and sk-private456; api_key=private789",
    }
    with caplog.at_level(logging.INFO, logger="billing_service.telemetry"):
        recorder.record("billing.policy_change", "REJECTED", "trace-3", details)
        details["requestedTokens"] = 9999
        await recorder.close()
    saved = repo.insert.call_args.args[0]["detail"]
    assert saved["requestedTokens"] == 1000
    assert saved["messagePreview"] == "[REDACTED]"
    serialized = json.dumps(saved) + caplog.text
    for secret in (
        "private customer request",
        "private-key",
        "private-token",
        "confidential-token",
        "user:password",
        "glpat-private123",
        "sk-private456",
        "private789",
    ):
        assert secret not in serialized


@pytest.mark.asyncio
async def test_full_queue_keeps_json_log_without_blocking(caplog):
    repo = repository()
    recorder = EventRecorder(repo, queue_size=1)
    with caplog.at_level(logging.INFO, logger="billing_service.telemetry"):
        recorder.record("billing.policy_change", "OK", "first", {})
        recorder.record("billing.policy_change", "OK", "second", {})
        await recorder.close()
    repo.insert.assert_awaited_once()
    logs = [json.loads(record.message) for record in caplog.records]
    assert [entry["trace_id"] for entry in logs if "point" in entry] == ["first", "second"]
    assert any(entry.get("event") == "telemetry.queue_full" for entry in logs)


@pytest.mark.asyncio
async def test_close_cancels_stuck_write_within_bound(caplog):
    repo = repository()
    cancelled = asyncio.Event()

    async def hang(event):
        try:
            await asyncio.Event().wait()
        finally:
            cancelled.set()

    repo.insert.side_effect = hang
    recorder = EventRecorder(repo, close_timeout=0.01)
    recorder.record("billing.policy_change", "OK", "trace-4", {})
    await asyncio.wait_for(recorder.close(), timeout=1)
    assert cancelled.is_set()
    assert "telemetry.shutdown_timeout" in caplog.text


@pytest.mark.asyncio
async def test_cleanup_uses_90_day_cutoff_and_stops_on_close():
    repo = repository()
    recorder = EventRecorder(repo)
    before = datetime.now(UTC)
    task = asyncio.create_task(recorder.run_cleanup())
    await asyncio.sleep(0)
    after = datetime.now(UTC)
    repo.purge_before.assert_awaited_once()
    cutoff = repo.purge_before.call_args.args[0]
    assert before - timedelta(days=90) <= cutoff <= after - timedelta(days=90)
    await recorder.close()
    await asyncio.wait_for(task, timeout=1)


@pytest.mark.asyncio
async def test_cleanup_failure_does_not_escape_or_retry_immediately(caplog):
    repo = repository()
    repo.purge_before.side_effect = RuntimeError("secret-cleanup-detail")
    recorder = EventRecorder(repo)
    task = asyncio.create_task(recorder.run_cleanup())
    await asyncio.sleep(0)
    await recorder.close()
    await asyncio.wait_for(task, timeout=1)
    repo.purge_before.assert_awaited_once()
    assert "telemetry.cleanup_failed" in caplog.text
    assert "secret-cleanup-detail" not in caplog.text


def test_record_without_event_loop_still_logs_without_raising(caplog):
    recorder = EventRecorder(repository())
    with caplog.at_level(logging.INFO, logger="billing_service.telemetry"):
        recorder.record("billing.policy_change", "OK", "trace-5", {})
    entries = [json.loads(record.message) for record in caplog.records]
    assert entries[0]["point"] == "billing.policy_change"
    assert entries[1]["event"] == "telemetry.record_failed"


def test_cyclic_or_large_details_are_bounded():
    recursive = {}
    recursive["child"] = recursive
    clean = redact(recursive)
    assert "TRUNCATED" in json.dumps(clean)
    assert len(redact({"values": list(range(500))})["values"]) == 200
