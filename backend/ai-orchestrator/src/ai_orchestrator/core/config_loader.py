"""加载并严格校验 config/ 目录（文档 4.5、7.3）。

任何一处错误都会让服务拒绝启动：未知字段、重复 id、引用不存在的服务 / Tool / Agent /
模型角色 / 预算档位、schema 文件缺失或不合法、引用了未实现的插件。
所有错误一次性收集后报告，方便一次改完。
"""

import json
import re
from pathlib import Path
from typing import Any

import yaml
from jsonschema import Draft202012Validator
from jsonschema.exceptions import SchemaError
from pydantic import ValidationError

from ai_orchestrator.core.config_models import (
    AgentConfig,
    AppConfig,
    BudgetConfig,
    ModeConfig,
    ModelsConfig,
    RuntimeConfig,
    ServiceConfig,
    ToolConfig,
    parse_duration_seconds,
)
from ai_orchestrator.core.errors import ConfigError

# Tool 路径和 query 里可以直接引用的请求上下文变量，不需要 LLM 提供
CONTEXT_VARS = frozenset({"projectId", "workspaceId", "userId"})

_PLACEHOLDER = re.compile(r"\{(\w+)\}")


def load_config(config_dir: Path) -> AppConfig:
    loader = _Loader(config_dir)
    config = loader.load()
    if loader.errors:
        details = "\n  - ".join(loader.errors)
        raise ConfigError(f"配置校验失败（{config_dir}）：\n  - {details}")
    assert config is not None
    return config


class _Loader:
    def __init__(self, config_dir: Path) -> None:
        self.dir = config_dir
        self.errors: list[str] = []

    # ---------- 读取 ----------

    def _read_yaml(self, name: str) -> Any:
        path = self.dir / name
        if not path.is_file():
            self.errors.append(f"缺少配置文件 {name}")
            return None
        with path.open(encoding="utf-8") as f:
            return yaml.safe_load(f)

    def _parse(self, model, data: Any, where: str):
        try:
            return model.model_validate(data)
        except ValidationError as e:
            for err in e.errors():
                loc = ".".join(str(p) for p in err["loc"])
                self.errors.append(f"{where}: {loc} {err['msg']}")
            return None

    def _parse_list(self, model, name: str, key: str = "id") -> dict[str, Any]:
        raw = self._read_yaml(name) or []
        if not isinstance(raw, list):
            self.errors.append(f"{name} 顶层应为列表")
            return {}
        result: dict[str, Any] = {}
        for i, item in enumerate(raw):
            parsed = self._parse(model, item, f"{name}[{i}]")
            if parsed is None:
                continue
            item_id = getattr(parsed, key)
            if item_id in result:
                self.errors.append(f"{name}: 重复的 {key} {item_id!r}")
            result[item_id] = parsed
        return result

    def _load_schema(self, rel: str, where: str, schemas: dict[str, dict]) -> None:
        if rel in schemas:
            return
        path = self.dir / rel
        if not path.is_file():
            self.errors.append(f"{where}: schema 文件不存在 {rel}")
            return
        try:
            schema = json.loads(path.read_text(encoding="utf-8"))
            Draft202012Validator.check_schema(schema)
        except (json.JSONDecodeError, SchemaError) as e:
            self.errors.append(f"{where}: schema 不合法 {rel}: {e}")
            return
        schemas[rel] = schema

    def _load_prompt(self, rel: str, where: str, prompts: dict[str, str]) -> None:
        if rel in prompts:
            return
        path = self.dir / rel
        if not path.is_file():
            self.errors.append(f"{where}: prompt 文件不存在 {rel}")
            return
        prompts[rel] = path.read_text(encoding="utf-8")

    # ---------- 主流程 ----------

    def load(self) -> AppConfig | None:
        runtime = self._parse(RuntimeConfig, self._read_yaml("runtime.yaml") or {}, "runtime.yaml")
        services = self._parse_list(ServiceConfig, "services.yaml", key="name")
        tools = self._parse_list(ToolConfig, "tools.yaml")
        agents = self._parse_list(AgentConfig, "agents.yaml")
        modes = self._parse_list(ModeConfig, "modes.yaml")
        models = self._parse(ModelsConfig, self._read_yaml("models.yaml") or {}, "models.yaml")
        budget = self._parse(BudgetConfig, self._read_yaml("budget.yaml") or {}, "budget.yaml")
        if runtime is None or models is None or budget is None:
            return None
        self._load_plugin_modules(runtime.plugin_modules)

        schemas: dict[str, dict] = {}
        prompts: dict[str, str] = {}
        for key, rel in runtime.prompts.model_dump().items():
            if rel is not None:
                self._load_prompt(rel, f"runtime.yaml prompts.{key}", prompts)
        self._check_memory(runtime, models, budget, schemas)
        self._check_tools(tools, services, schemas)
        self._check_agents(agents, tools, models, schemas, prompts)
        self._check_modes(modes, agents, budget)
        self._check_plugins(runtime, services, tools, agents)
        try:
            parse_duration_seconds(runtime.action_default_expires_in)
        except ValueError as e:
            self.errors.append(f"runtime.yaml action_default_expires_in: {e}")

        if self.errors:
            return None
        return AppConfig(
            config_dir=self.dir,
            runtime=runtime,
            services=services,
            tools=tools,
            agents=agents,
            modes=modes,
            models=models,
            budget=budget,
            schemas=schemas,
            prompts=prompts,
        )

    def _load_plugin_modules(self, modules: list[str]) -> None:
        from ai_orchestrator.plugins import load_plugins

        try:
            load_plugins(modules)
        except ImportError as e:
            self.errors.append(f"runtime.yaml plugin_modules: 无法加载 {e.name or e}")

    def _check_memory(self, runtime: RuntimeConfig, models: ModelsConfig, budget: BudgetConfig, schemas) -> None:
        """summary needs its prompt, model role and notes schema; without them the service must not start."""
        if runtime.context_strategy != "summary":
            return
        where = "runtime.yaml context_strategy: summary"
        if runtime.prompts.memory is None:
            self.errors.append(f"{where} 需要 prompts.memory")
        if runtime.prompts.condense is None:
            self.errors.append(f"{where} 需要 prompts.condense")
        if runtime.memory.extract_requirements and runtime.prompts.requirements is None:
            self.errors.append(f"{where} 需要 prompts.requirements（或把 memory.extract_requirements 设为 false）")
        if runtime.memory.model_role not in models.roles:
            self.errors.append(f"{where} 需要 models.yaml 定义模型角色 {runtime.memory.model_role!r}")
        self._load_schema(runtime.memory.notes_schema, f"{where} memory.notes_schema", schemas)
        for name, profile in budget.profiles.items():
            if runtime.memory.notes_max_tokens >= profile.history_tokens * runtime.memory.fold_target:
                self.errors.append(
                    f"runtime.yaml memory.notes_max_tokens 必须小于 budget.yaml profiles.{name}.history_tokens × fold_target"
                )
            if runtime.memory.hard_limit_tokens < profile.history_tokens:
                self.errors.append(
                    f"runtime.yaml memory.hard_limit_tokens 小于 budget.yaml profiles.{name}.history_tokens"
                )

    def _check_tools(self, tools: dict[str, ToolConfig], services, schemas) -> None:
        for tool in tools.values():
            where = f"tools.yaml {tool.id}"
            if tool.request.service not in services:
                self.errors.append(f"{where}: 引用了未登记的服务 {tool.request.service!r}")
            self._load_schema(tool.input_schema, where, schemas)
            props = set(schemas.get(tool.input_schema, {}).get("properties", {}))
            for name in _PLACEHOLDER.findall(tool.request.path):
                if name not in CONTEXT_VARS and name not in props:
                    self.errors.append(f"{where}: 路径变量 {{{name}}} 既不是上下文变量，也不在输入 schema 中")
            for field in tool.editable_fields:
                if field not in props:
                    self.errors.append(f"{where}: editable_fields 中的 {field!r} 不在输入 schema 中")

    def _check_agents(self, agents: dict[str, AgentConfig], tools, models: ModelsConfig, schemas, prompts) -> None:
        for agent in agents.values():
            where = f"agents.yaml {agent.id}"
            for tool_id in agent.tools:
                if tool_id not in tools:
                    self.errors.append(f"{where}: 引用了未登记的 Tool {tool_id!r}")
            if agent.model_role not in models.roles:
                self.errors.append(f"{where}: 未定义的模型角色 {agent.model_role!r}")
            self._load_schema(agent.output_schema, where, schemas)
            self._load_prompt(agent.prompt, where, prompts)

    def _check_modes(self, modes: dict[str, ModeConfig], agents, budget: BudgetConfig) -> None:
        for mode in modes.values():
            where = f"modes.yaml {mode.id}"
            for agent_id in mode.agents:
                if agent_id not in agents:
                    self.errors.append(f"{where}: 引用了未登记的 Agent {agent_id!r}")
            if mode.budget_profile not in budget.profiles:
                self.errors.append(f"{where}: 未定义的预算档位 {mode.budget_profile!r}")

    def _check_plugins(self, runtime: RuntimeConfig, services, tools, agents) -> None:
        # 延迟导入：各插件点的注册表在各自模块里，plugins.load_builtin_plugins() 负责把实现导入进来
        from ai_orchestrator.actions.approver_policies.base import approver_policies
        from ai_orchestrator.agents.deployment import deployments
        from ai_orchestrator.agents.hooks.base import agent_hooks
        from ai_orchestrator.billing.port import billing_providers
        from ai_orchestrator.context.base import context_strategies
        from ai_orchestrator.identity.base import identity_providers
        from ai_orchestrator.orchestration.planners.base import planners
        from ai_orchestrator.tools.connectors.base import connectors
        from ai_orchestrator.tools.outbound_auth.base import outbound_auths

        def need(registry, name: str, where: str) -> None:
            if name not in registry:
                self.errors.append(f"{where}: 未实现的 {registry.kind} 插件 {name!r}（已实现: {registry.names()}）")

        need(identity_providers, runtime.identity_provider, "runtime.yaml identity_provider")
        need(planners, runtime.planner, "runtime.yaml planner")
        need(context_strategies, runtime.context_strategy, "runtime.yaml context_strategy")
        need(billing_providers, runtime.billing, "runtime.yaml billing")
        for svc in services.values():
            need(outbound_auths, svc.outbound_auth, f"services.yaml {svc.name}")
        for tool in tools.values():
            need(connectors, tool.connector, f"tools.yaml {tool.id}")
            if tool.type == "WRITE":
                need(approver_policies, tool.effective_confirm_by, f"tools.yaml {tool.id} confirm_by")
        for agent in agents.values():
            need(deployments, agent.deployment, f"agents.yaml {agent.id} deployment")
            for hook in agent.hooks:
                need(agent_hooks, hook, f"agents.yaml {agent.id} hooks")
