import asyncio
import logging
from dataclasses import dataclass, field

import httpx
from redis.asyncio import Redis
from sqlalchemy import text
from sqlalchemy.ext.asyncio import AsyncEngine, async_sessionmaker, create_async_engine

from billing_service.balances import BalanceService
from billing_service.identity import CoreIdentity
from billing_service.persistence.repositories import (
    IntegrationEventsRepository,
    MemberCapsRepository,
    PolicyVersionsRepository,
    SubscriptionsRepository,
)
from billing_service.policy.loader import PolicyManager
from billing_service.policy.models import BillingPolicy
from billing_service.policy.sources import FilePolicySource, NacosPolicySource
from billing_service.quota.repository import ReservationsRepository
from billing_service.quota.service import QuotaService
from billing_service.settings import Settings
from billing_service.settlement.consumer import UsageConsumer
from billing_service.settlement.review import ExpiryReviewer
from billing_service.settlement.service import SettlementService
from billing_service.subscriptions import SubscriptionService
from billing_service.telemetry import EventRecorder


@dataclass
class Container:
    engine: AsyncEngine
    redis: Redis
    http: httpx.AsyncClient
    policies: PolicyManager
    subscriptions: SubscriptionService
    balances: BalanceService
    identity: CoreIdentity
    events: EventRecorder
    event_repository: IntegrationEventsRepository
    tasks: list[asyncio.Task] = field(default_factory=list)
    quota: QuotaService | None = None
    settlements: SettlementService | None = None
    consumer: UsageConsumer | None = None
    reviewer: ExpiryReviewer | None = None
    reconcile_fix: bool = False

    async def start(self):
        async with self.engine.connect() as connection:
            await connection.execute(text("SELECT 1"))
        await self.redis.ping()
        await self.policies.start()
        self.tasks = [
            asyncio.create_task(self.balances.run_refresh(), name="billing-cache-refresh"),
            asyncio.create_task(self.events.run_cleanup(), name="billing-event-cleanup"),
        ]

        if self.quota is not None:
            self.tasks.append(asyncio.create_task(self.quota.run_expiry(), name="billing-expiry"))
        if self.settlements is not None:
            self.tasks.append(
                asyncio.create_task(
                    self.settlements.run_reconciliation(self.reconcile_fix), name="billing-reconcile"
                )
            )
        if self.consumer is not None:
            self.tasks.append(asyncio.create_task(self.consumer.run(), name="billing-usage-consumer"))
        if self.reviewer is not None:
            self.tasks.append(asyncio.create_task(self.reviewer.run_forever(), name="billing-expiry-review"))

    async def close(self):
        async def close_resource(operation):
            try:
                async with asyncio.timeout(6):
                    await operation()
            except Exception as error:
                logging.getLogger(__name__).error(
                    "Billing resource cleanup failed type=%s", type(error).__name__
                )

        await close_resource(self.policies.close)
        for task in self.tasks:
            task.cancel()
        await asyncio.gather(*self.tasks, return_exceptions=True)
        await close_resource(self.events.close)
        await close_resource(self.http.aclose)
        await close_resource(self.redis.aclose)
        await close_resource(self.engine.dispose)


def build_container(settings: Settings) -> Container:
    engine = create_async_engine(
        settings.database_url,
        pool_pre_ping=True,
        connect_args={"timeout": settings.dependency_timeout_seconds},
    )
    sessions = async_sessionmaker(engine, expire_on_commit=False)
    redis = Redis.from_url(
        settings.redis_url,
        decode_responses=True,
        socket_connect_timeout=settings.dependency_timeout_seconds,
        socket_timeout=settings.dependency_timeout_seconds,
    )
    http = httpx.AsyncClient(timeout=settings.dependency_timeout_seconds)
    event_repository = IntegrationEventsRepository(sessions)
    events = EventRecorder(event_repository)
    source = (
        FilePolicySource(settings.policy_file)
        if settings.policy_source == "file"
        else NacosPolicySource(settings.nacos_server_addr, settings.nacos_username, settings.nacos_password)
    )
    policies = PolicyManager(
        source, settings.policy_snapshot_path, PolicyVersionsRepository(sessions), events
    )
    subscriptions = SubscriptionService(SubscriptionsRepository(sessions), policies)
    balances = BalanceService(
        redis, subscriptions, MemberCapsRepository(sessions), policies, settings.cache_refresh_seconds
    )

    async def validate_change(previous: BillingPolicy | None, candidate: BillingPolicy) -> None:
        for subscription in await subscriptions.repository.list_all():
            referenced = {subscription.plan_name, subscription.pending_plan_name} - {None}
            if referenced - set(candidate.plans):
                raise ValueError("The policy must retain active and pending subscription plans")

    policies.validate_change = validate_change
    policies.on_change = balances.refresh_all
    container = Container(
        engine,
        redis,
        http,
        policies,
        subscriptions,
        balances,
        CoreIdentity(http, settings.core_service_url, events),
        events,
        event_repository,
    )

    container.quota = QuotaService(
        redis, subscriptions, balances, policies, events, ReservationsRepository(sessions)
    )
    container.settlements = SettlementService(sessions, container.quota, subscriptions, policies, events)
    container.quota.confirm_handler = container.settlements.confirm
    container.reconcile_fix = settings.reconcile_fix
    if settings.expiry_review_enabled:
        container.reviewer = ExpiryReviewer(
            sessions, container.settlements, http, settings.orchestrator_url, events
        )
    if settings.mq_enabled:
        container.consumer = UsageConsumer(settings.rabbitmq_url, container.settlements, events)
    return container
