import importlib.util
from pathlib import Path
from unittest.mock import Mock

import httpx
import pytest

from ai_orchestrator.model_gateway.gateway import _provider_options


@pytest.fixture
def verifier(tmp_path, monkeypatch):
    path = Path(__file__).resolve().parents[1] / "scripts/verify_deepseek.py"
    spec = importlib.util.spec_from_file_location("deepseek_verification", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    monkeypatch.setattr(module, "ROOT", tmp_path)
    monkeypatch.delenv("DEEPSEEK_API_KEY", raising=False)
    monkeypatch.delenv("DEEPSEEK_MODEL", raising=False)
    (tmp_path / "config").mkdir()
    (tmp_path / "config/models.yaml").write_text(
        "roles:\n  agent:\n    primary: deepseek/deepseek-flash\n", encoding="utf-8",
    )
    return module


def configure_fake_key(verifier):
    (verifier.ROOT / ".env.live").write_text("DEEPSEEK_API_KEY=unit-test-key\n", encoding="utf-8")


def response(path, payload, status=200):
    return httpx.Response(status, json=payload, request=httpx.Request("GET", "https://api.deepseek.com" + path))


@pytest.mark.parametrize("configured,requested,expected", [
    ("deepseek/deepseek-chat", None, "deepseek/deepseek-flash"),
    ("deepseek/deepseek-flash", None, "deepseek/deepseek-flash"),
    ("deepseek/deepseek-flash", "deepseek-v4-pro", "deepseek/deepseek-v4-pro"),
])
def test_model_selection_uses_actual_account_list(verifier, configured, requested, expected):
    assert verifier.choose_model({"deepseek-flash", "deepseek-v4-pro"}, requested, configured) == expected


def test_explicit_unknown_model_is_not_silently_replaced(verifier):
    with pytest.raises(ValueError):
        verifier.choose_model({"deepseek-flash"}, "unknown-model", "deepseek/deepseek-flash")


def test_missing_key_never_calls_network(verifier, monkeypatch):
    get = Mock(side_effect=AssertionError("Unexpected network request"))
    monkeypatch.setattr(verifier.httpx, "get", get)
    assert verifier.main([]) == 2
    get.assert_not_called()


def test_invalid_key_stops_before_generation(verifier, monkeypatch, capsys):
    configure_fake_key(verifier)
    monkeypatch.setattr(verifier.httpx, "get", Mock(return_value=response("/models", {}, 401)))
    popen = Mock(side_effect=AssertionError("Generation must not start"))
    monkeypatch.setattr(verifier.subprocess, "Popen", popen)
    assert verifier.main([]) == 2
    popen.assert_not_called()
    assert "401" in capsys.readouterr().out


def test_empty_balance_stops_before_generation(verifier, monkeypatch, capsys):
    configure_fake_key(verifier)
    monkeypatch.setattr(verifier.httpx, "get", Mock(side_effect=[
        response("/models", {"data": [{"id": "deepseek-flash"}]}),
        response("/user/balance", {"is_available": False}),
    ]))
    popen = Mock(side_effect=AssertionError("Generation must not start"))
    monkeypatch.setattr(verifier.subprocess, "Popen", popen)
    assert verifier.main([]) == 2
    popen.assert_not_called()
    assert "insufficient" in capsys.readouterr().out


def test_check_only_does_not_run_paid_generation(verifier, monkeypatch):
    configure_fake_key(verifier)
    monkeypatch.setattr(verifier.httpx, "get", Mock(side_effect=[
        response("/models", {"data": [{"id": "deepseek-flash"}]}),
        response("/user/balance", {"is_available": True}),
    ]))
    popen = Mock(side_effect=AssertionError("Generation must not start"))
    monkeypatch.setattr(verifier.subprocess, "Popen", popen)
    assert verifier.main(["--check-only"]) == 0
    popen.assert_not_called()


def test_test_output_redacts_key_in_console_and_saved_log(verifier, monkeypatch, capsys):
    configure_fake_key(verifier)
    monkeypatch.setattr(verifier.httpx, "get", Mock(side_effect=[
        response("/models", {"data": [{"id": "deepseek-flash"}]}),
        response("/user/balance", {"is_available": True}),
    ]))

    class FakeProcess:
        stdout = ("Diagnostic containing unit-test-key\n", "9 passed\n")

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

        def wait(self):
            return 0

    popen = Mock(return_value=FakeProcess())
    monkeypatch.setattr(verifier.subprocess, "Popen", popen)
    assert verifier.main([]) == 0
    console = capsys.readouterr().out
    log = (verifier.ROOT / "reports/deepseek/latest.log").read_text(encoding="utf-8")
    assert "unit-test-key" not in console and "unit-test-key" not in log
    assert "[REDACTED]" in console and "[REDACTED]" in log
    assert popen.call_args.kwargs["env"]["DEEPSEEK_MODEL"] == "deepseek/deepseek-flash"


@pytest.mark.parametrize("model,expected", [
    ("deepseek/deepseek-flash", {"extra_body": {"thinking": {"type": "disabled"}}}),
    ("ollama_chat/example", {}),
])
def test_thinking_override_is_limited_to_deepseek(model, expected):
    assert _provider_options(model) == expected
