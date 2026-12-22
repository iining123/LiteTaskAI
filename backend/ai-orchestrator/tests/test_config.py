"""仓库里的 config/ 必须始终能通过启动校验。"""

import shutil
from pathlib import Path

import pytest
import yaml

from ai_orchestrator.core.config_loader import load_config
from ai_orchestrator.core.errors import ConfigError
from ai_orchestrator.plugins import load_plugins

CONFIG_DIR = Path(__file__).resolve().parents[1] / "config"


@pytest.fixture(autouse=True)
def _plugins():
    load_plugins()


def test_repository_config_is_valid():
    config = load_config(CONFIG_DIR)
    assert set(config.agents) == {"progress", "knowledge", "risk", "planning"}
    assert all(t.effective_confirm_by == "SELF" for t in config.tools.values() if t.type == "WRITE")


def _copy_with(tmp_path: Path, filename: str, mutate) -> Path:
    target = tmp_path / "config"
    shutil.copytree(CONFIG_DIR, target)
    path = target / filename
    data = yaml.safe_load(path.read_text(encoding="utf-8"))
    mutate(data)
    path.write_text(yaml.safe_dump(data, allow_unicode=True), encoding="utf-8")
    return target


def test_unimplemented_confirm_policy_is_rejected(tmp_path):
    def mutate(tools):
        next(t for t in tools if t["id"] == "create_task")["confirm_by"] = "PROJECT_ADMIN"

    with pytest.raises(ConfigError, match="approver_policy"):
        load_config(_copy_with(tmp_path, "tools.yaml", mutate))


def test_unknown_tool_in_agent_is_rejected(tmp_path):
    def mutate(agents):
        agents[0]["tools"].append("no_such_tool")

    with pytest.raises(ConfigError, match="no_such_tool"):
        load_config(_copy_with(tmp_path, "agents.yaml", mutate))


def test_unknown_field_is_rejected(tmp_path):
    def mutate(services):
        services[0]["timeout"] = 1000  # 拼错的字段名

    with pytest.raises(ConfigError, match="timeout"):
        load_config(_copy_with(tmp_path, "services.yaml", mutate))


def test_write_tool_cannot_retry(tmp_path):
    def mutate(tools):
        next(t for t in tools if t["id"] == "add_comment")["retries"] = 1

    with pytest.raises(ConfigError, match="重试"):
        load_config(_copy_with(tmp_path, "tools.yaml", mutate))
