from dataclasses import dataclass
from pathlib import PurePosixPath

import httpx
from redis.asyncio import Redis
from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker

from ai_orchestrator.actions.approver_policies.base import approver_policies
from ai_orchestrator.actions.service import ActionService
from ai_orchestrator.agents.deployment import create_deployment
from ai_orchestrator.agents.dispatcher import AgentDispatcher
from ai_orchestrator.agents.hooks.base import agent_hooks
from ai_orchestrator.agents.runner import AgentRunner
from ai_orchestrator.billing.events import BillingEvents
from ai_orchestrator.billing.http import HttpBilling
from ai_orchestrator.billing.port import billing_providers
from ai_orchestrator.context.base import MemoryDeps, context_strategies
from ai_orchestrator.core.config_models import AppConfig
from ai_orchestrator.core.errors import ConfigError
from ai_orchestrator.core.tasks import TaskSupervisor
from ai_orchestrator.identity.base import IdentityProvider, identity_providers
from ai_orchestrator.identity.project_access import ProjectAccessChecker
from ai_orchestrator.identity.workspace_access import WorkspaceAdminChecker
from ai_orchestrator.messaging.outbox import OutboxRelay
from ai_orchestrator.messaging.rabbitmq import RabbitPublisher
from ai_orchestrator.model_gateway.gateway import ModelGateway
from ai_orchestrator.orchestration.intent import IntentClassifier
from ai_orchestrator.orchestration.orchestrator import Orchestrator
from ai_orchestrator.orchestration.planners.base import create_planner
from ai_orchestrator.orchestration.synthesis import Synthesizer
from ai_orchestrator.persistence.db import create_engine, create_session_factory
from ai_orchestrator.persistence.repositories import Repositories
from ai_orchestrator.settings import Settings
from ai_orchestrator.streaming.publisher import EventPublisher
from ai_orchestrator.streaming.sse import create_redis
from ai_orchestrator.tools.connectors.base import create_connector
from ai_orchestrator.tools.outbound_auth.base import outbound_auths
from ai_orchestrator.tools.runtime import ToolRuntime
from ai_orchestrator.tracing.integration_events import IntegrationEvents
from ai_orchestrator.tracing.tracer import Tracer
from ai_orchestrator.usage.direct import DirectUsageSender
from ai_orchestrator.usage.recorder import UsageRecorder
from ai_orchestrator.usage.reporter import UsageReporter
from ai_orchestrator.usage.stats import UsageStats

CORE_SERVICE = "core-service"


@dataclass
class Container:
    settings: Settings
    config: AppConfig
    http: httpx.AsyncClient
    redis: Redis
    engine: AsyncEngine
    sessions: async_sessionmaker[AsyncSession]
    repos: Repositories
    identity: IdentityProvider
    orchestrator: Orchestrator
    actions: ActionService
    tracer: Tracer
    integration_events: IntegrationEvents
    workspace_admin: WorkspaceAdminChecker
    project_access: ProjectAccessChecker
    usage_stats: UsageStats
    usage_reporter: UsageReporter
    rabbit: RabbitPublisher
    outbox_relay: OutboxRelay
    tasks: TaskSupervisor


def build_container(settings: Settings, config: AppConfig) -> Container:
    if CORE_SERVICE not in config.services:
        raise ConfigError(f"services.yaml must register {CORE_SERVICE} for project access checks")
    rt = config.runtime

    http = httpx.AsyncClient()
    redis = create_redis(settings.redis_url)
    engine = create_engine(settings.database_url)
    sessions = create_session_factory(engine)
    repos = Repositories.create(sessions)
    events = EventPublisher(redis)
    usage = UsageRecorder(repos.usage)
    tracer = Tracer(repos.trace)
    integration_events = IntegrationEvents(sessions)
    tasks = TaskSupervisor()
    billing_events = BillingEvents(sessions, tasks)
    billing = billing_providers.get(rt.billing)()
    if isinstance(billing, HttpBilling):
        if "billing-service" not in config.services:
            raise ConfigError("services.yaml must register billing-service for HTTP billing")
        billing.configure(http, config.services["billing-service"], billing_events)
    models = ModelGateway(config.models, usage, tracer)
    direct = (
        DirectUsageSender(http, config.services["billing-service"])
        if settings.usage_direct_enabled and "billing-service" in config.services
        else None
    )
    usage_reporter = UsageReporter(
        sessions, rt.billing_capability, integration_events, mq_enabled=settings.mq_enabled, direct=direct,
    )

    used_connectors = {t.connector for t in config.tools.values()}
    used_auths = {s.outbound_auth for s in config.services.values()}
    used_policies = {t.effective_confirm_by for t in config.tools.values() if t.type == "WRITE"}
    used_hooks = {h for a in config.agents.values() for h in a.hooks}
    used_deployments = {a.deployment for a in config.agents.values()}

    connector_impls = {name: create_connector(name, client=http) for name in used_connectors}
    auth_impls = {name: outbound_auths.get(name)() for name in used_auths}
    policy_impls = {name: approver_policies.get(name)() for name in used_policies}
    hook_impls = {name: agent_hooks.get(name)() for name in used_hooks}

    actions = ActionService(
        config, policy_impls, connector_impls, auth_impls, repos.actions, repos.conversations, repos.requests,
        events, usage, tracer,
    )
    tool_runtime = ToolRuntime(config, connector_impls, auth_impls, actions, events, usage, tracer)
    runner = AgentRunner(config, models, tool_runtime, hook_impls, events, repos, tracer)
    deployment_impls = {name: create_deployment(name, runner=runner) for name in used_deployments}
    memory_prompt = rt.prompts.memory
    context_strategy = context_strategies.get(rt.context_strategy)(
        MemoryDeps(
            messages=repos.conversations,
            memories=repos.memories,
            requests=repos.requests,
            models=models,
            tracer=tracer,
            config=rt.memory,
            prompt=config.prompts.get(memory_prompt) if memory_prompt else None,
            prompt_version=PurePosixPath(memory_prompt).name if memory_prompt else None,
            schema=config.schemas.get(rt.memory.notes_schema),
            integration_events=integration_events,
            redis=redis,
            condensed=repos.condensed,
            condense_prompt=config.prompts.get(rt.prompts.condense) if rt.prompts.condense else None,
            requirements_prompt=(
                config.prompts.get(rt.prompts.requirements) if rt.prompts.requirements else None
            ),
        )
    )

    project_access = ProjectAccessChecker(http, config.services[CORE_SERVICE].base_url)
    orchestrator = Orchestrator(
        config=config,
        access_checker=project_access,
        billing=billing,
        intent=IntentClassifier(
            models,
            config.prompts[rt.prompts.intent]
            + "\nMode descriptions:\n"
            + "\n".join(f"{mode.id}: {mode.description}" for mode in config.modes.values()),
            list(config.modes),
        ),
        planner=create_planner(rt.planner, model_gateway=models, prompt=config.prompts[rt.prompts.planner]),
        context_strategy=context_strategy,
        agent_dispatcher=AgentDispatcher(config, deployment_impls),
        synthesizer=Synthesizer(models, config.prompts[rt.prompts.synthesis], events),
        events=events,
        repositories=repos,
        usage_reporter=usage_reporter,
        redis=redis,
        actions=actions,
        tracer=tracer,
        billing_events=billing_events,
        tasks=tasks,
    )
    rabbit = RabbitPublisher(settings.rabbitmq_url)
    return Container(
        settings=settings,
        config=config,
        http=http,
        redis=redis,
        engine=engine,
        sessions=sessions,
        repos=repos,
        identity=identity_providers.get(rt.identity_provider)(),
        orchestrator=orchestrator,
        actions=actions,
        tracer=tracer,
        integration_events=integration_events,
        workspace_admin=WorkspaceAdminChecker(http, config.services[CORE_SERVICE].base_url),
        project_access=project_access,
        usage_stats=UsageStats(sessions),
        usage_reporter=usage_reporter,
        rabbit=rabbit,
        outbox_relay=OutboxRelay(sessions, rabbit, integration_events),
        tasks=tasks,
    )
