"""插件加载。

内置实现列在 BUILTIN_PLUGIN_MODULES；新增内置插件时在这里加一行。
外部插件包可以挂载进容器，在 runtime.yaml 的 plugin_modules 里登记，不改本服务代码。
"""

import importlib

BUILTIN_PLUGIN_MODULES = (
    "ai_orchestrator.identity.gateway_headers",
    "ai_orchestrator.billing.noop",
    "ai_orchestrator.billing.http",
    "ai_orchestrator.actions.approver_policies.self_policy",
    "ai_orchestrator.context.truncate",
    "ai_orchestrator.context.summary",
    "ai_orchestrator.tools.connectors.http",
    "ai_orchestrator.tools.outbound_auth.forward_user_headers",
    "ai_orchestrator.orchestration.planners.llm_planner",
    "ai_orchestrator.agents.deployment",
)


def load_plugins(extra_modules: list[str] | tuple[str, ...] = ()) -> None:
    for module in (*BUILTIN_PLUGIN_MODULES, *extra_modules):
        importlib.import_module(module)
