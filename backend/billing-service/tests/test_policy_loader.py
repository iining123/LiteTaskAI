import asyncio
from pathlib import Path
from unittest.mock import AsyncMock, Mock

import pytest
import yaml

from billing_service.policy.loader import PolicyLoadError, PolicyManager
from billing_service.policy.models import parse_policy
from billing_service.policy.sources import FilePolicySource, NacosPolicySource, PolicySourceUnavailable


@pytest.fixture
def policy_text():
    config_path = Path(__file__).parents[1] / "config" / "billing.yaml"
    policy = yaml.safe_load(config_path.read_text(encoding="utf-8"))
    # Keep the reload test versions independent of releases of the default policy.
    policy["version"] = "2026-11-03.1"
    return yaml.safe_dump(policy)


class Source:
    def __init__(self, content, name="file"):
        self.content = content
        self.name = name
        self.error = None
        self.watch_error = None
        self.callback = None
        self.closed = False
        self.operations = []

    async def read(self):
        self.operations.append("read")
        if self.error:
            raise self.error
        return self.content

    async def watch(self, callback):
        self.operations.append("watch")
        if self.watch_error:
            raise self.watch_error
        self.callback = callback

    async def close(self):
        self.closed = True


class Versions:
    def __init__(self):
        self.rows = []
        self.error = None
        self.inspect = None

    async def store(self, policy, source):
        if self.inspect:
            self.inspect(policy)
        if self.error:
            raise self.error
        self.rows.append((policy.version, source))


def manager(tmp_path, source, callback=None):
    return PolicyManager(source, tmp_path / "snapshot.json", Versions(), Mock(), callback)


@pytest.mark.asyncio
async def test_initial_load_watches_then_persists_snapshot_before_callback(tmp_path, policy_text):
    source = Source(policy_text)
    callbacks = []
    instance = manager(tmp_path, source)

    async def changed(old, new):
        assert old is None
        assert instance.current is new
        assert instance.versions.rows == [(new.version, "file")]
        assert parse_policy(instance.snapshot_path.read_text()).version == new.version
        callbacks.append(new.version)

    instance.on_change = changed
    await instance.start()
    assert source.operations == ["watch", "read"]
    assert callbacks == ["2026-11-03.1"]
    instance.events.record.assert_called_once_with(
        point="billing.policy_change",
        outcome="OK",
        trace_id="policy",
        detail={"version": "2026-11-03.1", "source": "file", "errors": []},
    )
    await instance.close()


@pytest.mark.asyncio
async def test_new_version_is_persisted_before_switch(tmp_path, policy_text):
    source = Source(policy_text)
    instance = manager(tmp_path, source)
    await instance.start()
    old = instance.current
    snapshot_before = instance.snapshot_path.read_text()
    source.content = policy_text.replace("2026-11-03.1", "2026-11-03.2")

    def inspect(candidate):
        assert candidate.version == "2026-11-03.2"
        assert instance.current is old
        assert instance.snapshot_path.read_text() == snapshot_before

    instance.versions.inspect = inspect
    current = await instance.reload()
    assert current.version == "2026-11-03.2"
    assert instance.current is current
    await instance.close()


@pytest.mark.asyncio
async def test_invalid_update_preserves_active_policy_and_snapshot(tmp_path, policy_text):
    source = Source(policy_text)
    instance = manager(tmp_path, source)
    await instance.start()
    old = instance.current
    snapshot_before = instance.snapshot_path.read_text()
    source.content += "\npassword: private-secret-value\n"
    with pytest.raises(PolicyLoadError):
        await instance.reload()
    assert instance.current is old
    assert instance.snapshot_path.read_text() == snapshot_before
    assert instance.events.record.call_args.kwargs["outcome"] == "REJECTED"
    assert "private-secret-value" not in repr(instance.events.record.call_args)
    assert "password" not in repr(instance.events.record.call_args)
    await instance.close()


@pytest.mark.asyncio
async def test_persistence_failure_does_not_switch_policy(tmp_path, policy_text):
    source = Source(policy_text)
    instance = manager(tmp_path, source)
    await instance.start()
    old = instance.current
    snapshot_before = instance.snapshot_path.read_text()
    instance.versions.error = RuntimeError("database-password=secret")
    source.content = policy_text.replace("2026-11-03.1", "2026-11-03.2")
    with pytest.raises(PolicyLoadError):
        await instance.reload()
    assert instance.current is old
    assert instance.snapshot_path.read_text() == snapshot_before
    assert "secret" not in repr(instance.events.record.call_args)
    await instance.close()


@pytest.mark.asyncio
async def test_snapshot_failure_does_not_switch_policy(tmp_path, policy_text, monkeypatch):
    source = Source(policy_text)
    instance = manager(tmp_path, source)
    await instance.start()
    old = instance.current
    snapshot_before = instance.snapshot_path.read_text()
    source.content = policy_text.replace("2026-11-03.1", "2026-11-03.2")
    monkeypatch.setattr("billing_service.policy.loader.os.replace", Mock(side_effect=OSError("disk full")))
    with pytest.raises(PolicyLoadError):
        await instance.reload()
    assert instance.current is old
    assert instance.snapshot_path.read_text() == snapshot_before
    assert list(tmp_path.iterdir()) == [instance.snapshot_path]
    await instance.close()


@pytest.mark.asyncio
async def test_nacos_offline_boots_validated_snapshot_then_reconnects(tmp_path, policy_text):
    source = Source(policy_text, "nacos")
    source.error = PolicySourceUnavailable("offline")
    source.watch_error = PolicySourceUnavailable("offline")
    updated = asyncio.Event()

    async def changed(old, new):
        if new.version == "2026-11-03.2":
            updated.set()

    instance = manager(tmp_path, source, changed)
    instance.poll_interval = 0.01
    instance.snapshot_path.write_text(policy_text)
    await instance.start()
    assert instance.current.version == "2026-11-03.1"
    source.content = policy_text.replace("2026-11-03.1", "2026-11-03.2")
    source.error = source.watch_error = None
    await asyncio.wait_for(updated.wait(), timeout=2)
    assert source.callback is not None
    assert instance.current.version == "2026-11-03.2"
    await instance.close()
    assert source.closed
    assert instance._poller is None


@pytest.mark.asyncio
async def test_nacos_missing_snapshot_fails_startup(tmp_path, policy_text):
    source = Source(policy_text, "nacos")
    source.error = PolicySourceUnavailable("offline")
    instance = manager(tmp_path, source)
    with pytest.raises(PolicyLoadError):
        await instance.start()
    with pytest.raises(RuntimeError, match="not been loaded"):
        _ = instance.current
    assert source.closed
    assert not instance.versions.rows


@pytest.mark.asyncio
async def test_invalid_live_policy_does_not_fall_back_to_snapshot(tmp_path, policy_text):
    source = Source("broken: [", "nacos")
    instance = manager(tmp_path, source)
    instance.snapshot_path.write_text(policy_text)
    with pytest.raises(PolicyLoadError):
        await instance.start()
    assert not instance.versions.rows
    assert source.closed


@pytest.mark.asyncio
async def test_invalid_snapshot_is_rejected(tmp_path, policy_text):
    source = Source(policy_text, "nacos")
    source.error = PolicySourceUnavailable("offline")
    instance = manager(tmp_path, source)
    instance.snapshot_path.write_text("broken: [")
    with pytest.raises(PolicyLoadError):
        await instance.start()
    assert not instance.versions.rows


@pytest.mark.asyncio
async def test_file_source_requires_explicit_reload(tmp_path, policy_text):
    path = tmp_path / "billing.yaml"
    path.write_text(policy_text)
    source = FilePolicySource(path)
    instance = manager(tmp_path, source)
    await instance.start()
    path.write_text(policy_text.replace("2026-11-03.1", "2026-11-03.2"))
    assert instance.current.version == "2026-11-03.1"
    assert instance._poller is None
    await instance.reload()
    assert instance.current.version == "2026-11-03.2"
    await instance.close()


@pytest.mark.asyncio
async def test_file_missing_does_not_use_nacos_snapshot(tmp_path, policy_text):
    source = FilePolicySource(tmp_path / "missing.yaml")
    instance = manager(tmp_path, source)
    instance.snapshot_path.write_text(policy_text)
    with pytest.raises(PolicyLoadError):
        await instance.start()
    assert not instance.versions.rows


@pytest.mark.asyncio
async def test_callback_failure_keeps_committed_policy_for_cache_reconciliation(tmp_path, policy_text):
    source = Source(policy_text)

    async def changed(old, new):
        raise RuntimeError("redis-password=secret")

    instance = manager(tmp_path, source, changed)
    await instance.start()
    assert instance.current.version == "2026-11-03.1"
    assert instance.last_sync_error == "RuntimeError"
    assert instance.events.record.call_args.kwargs["outcome"] == "OK"
    assert "secret" not in repr(instance.events.record.call_args)
    await instance.close()


@pytest.mark.asyncio
async def test_duplicate_notifications_do_not_store_same_version_twice(tmp_path, policy_text):
    source = Source(policy_text, "nacos")
    instance = manager(tmp_path, source)
    await instance.start()
    source.content = policy_text.replace("2026-11-03.1", "2026-11-03.2")
    await asyncio.gather(source.callback(), source.callback(), source.callback())
    assert instance.versions.rows == [("2026-11-03.1", "nacos"), ("2026-11-03.2", "nacos")]
    await instance.close()


@pytest.mark.asyncio
async def test_telemetry_failure_does_not_prevent_policy_activation(tmp_path, policy_text):
    instance = manager(tmp_path, Source(policy_text))
    instance.events.record.side_effect = RuntimeError("unavailable")
    await instance.start()
    assert instance.current.version == "2026-11-03.1"
    await instance.close()


@pytest.mark.asyncio
async def test_nacos_adapter_uses_sdk_watch_and_forwards_threads_to_event_loop(policy_text):
    client = Mock()
    client.get_config.return_value = policy_text
    source = NacosPolicySource("nacos:8848")
    source._create_client = Mock(return_value=client)
    delivered = asyncio.Event()

    async def changed():
        delivered.set()

    await source.watch(changed)
    assert await source.read() == policy_text
    client.get_config.assert_called_once_with("billing.yaml", "LITETASK", timeout=3, no_snapshot=True)
    callback = client.add_config_watchers.call_args.args[2][0]
    await asyncio.to_thread(callback, {"content": "not logged"})
    await asyncio.wait_for(delivered.wait(), timeout=2)
    await source.close()
    client.remove_config_watcher.assert_called_once_with(
        "billing.yaml", "LITETASK", callback, remove_all=True
    )


@pytest.mark.asyncio
async def test_deleted_nacos_config_is_invalid_live_content():
    client = Mock()
    client.get_config.return_value = None
    source = NacosPolicySource("nacos:8848")
    source._create_client = Mock(return_value=client)
    assert await source.read() == ""
    await source.close()


@pytest.mark.asyncio
async def test_reference_validator_rejects_before_store_snapshot_and_switch(tmp_path, policy_text):
    source = Source(policy_text)
    instance = manager(tmp_path, source)
    await instance.start()
    old = instance.current
    snapshot = instance.snapshot_path.read_text()
    source.content = policy_text.replace("2026-11-03.1", "2026-11-03.2")
    validator = AsyncMock(side_effect=ValueError("A subscription references an unavailable plan"))
    instance.validate_change = validator
    with pytest.raises(PolicyLoadError):
        await instance.reload()
    assert validator.await_args.args[0] is old
    assert validator.await_args.args[1].version == "2026-11-03.2"
    assert instance.versions.rows == [("2026-11-03.1", "file")]
    assert instance.snapshot_path.read_text() == snapshot
    assert instance.current is old
    assert instance.events.record.call_args.kwargs["outcome"] == "REJECTED"
    await instance.close()


@pytest.mark.asyncio
async def test_startup_checks_existing_subscriptions_before_persisting(tmp_path, policy_text):
    instance = manager(tmp_path, Source(policy_text))
    instance.validate_change = AsyncMock(side_effect=ValueError("Missing subscribed plan"))
    with pytest.raises(PolicyLoadError):
        await instance.start()
    assert instance.validate_change.await_args.args[0] is None
    assert instance.versions.rows == []
    assert not instance.snapshot_path.exists()
    assert instance.source.closed


@pytest.mark.asyncio
async def test_live_reload_cannot_remove_even_unreferenced_plan(tmp_path, policy_text):
    source = Source(policy_text)
    instance = manager(tmp_path, source)
    await instance.start()
    old = instance.current
    snapshot = instance.snapshot_path.read_text()
    candidate = old.model_dump(mode="json")
    candidate["version"] = "2026-11-03.2"
    del candidate["plans"]["pro"]
    source.content = yaml.safe_dump(candidate)
    instance.validate_change = AsyncMock()
    with pytest.raises(PolicyLoadError):
        await instance.reload()
    assert instance.current is old
    assert instance.snapshot_path.read_text() == snapshot
    assert len(instance.versions.rows) == 1
    instance.validate_change.assert_not_awaited()
    await instance.close()


@pytest.mark.asyncio
async def test_live_reload_can_add_plan_and_change_default_while_retaining_old_plans(tmp_path, policy_text):
    source = Source(policy_text)
    instance = manager(tmp_path, source)
    await instance.start()
    candidate = instance.current.model_dump(mode="json")
    candidate["version"] = "2026-11-03.2"
    candidate["plans"]["enterprise"] = {"AI_REQUEST": {"quota": 5_000_000}}
    candidate["default_plan"] = "pro"
    source.content = yaml.safe_dump(candidate)
    instance.validate_change = AsyncMock()
    policy = await instance.reload()
    assert policy.default_plan == "pro"
    assert policy.plans["free"]["AI_REQUEST"].quota == 1_000_000
    assert policy.plans["enterprise"]["AI_REQUEST"].quota == 5_000_000
    instance.validate_change.assert_awaited_once()
    await instance.close()
