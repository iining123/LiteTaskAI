# Demo B P1 billing handoff

P1 provides the billing service lifecycle, validated policy, subscriptions, billing periods,
balance and member-cap APIs, and shared persistence and telemetry infrastructure. The base
branch is `refactor/orchestrator-framework` at `85c4b490`.

## Runtime and dependencies

Run the service on port 8085. `billing_service.main:app` is the ASGI application.
`billing_service.settings.Settings` reads `DATABASE_URL`, `REDIS_URL`, `RABBITMQ_URL`,
`POLICY_SOURCE`, `NACOS_SERVER_ADDR`, and `CORE_SERVICE_URL`. The database is the independent
`litetask_billing` PostgreSQL database. The SQLAlchemy application connection uses asyncpg.

`billing_service.container.build_container(settings)` assembles the dependencies. The container
exposes `engine`, `redis`, `http`, `policies`, `subscriptions`, `balances`, `identity`, `events`,
and `event_repository`. Its asynchronous `start()` and `close()` methods own startup and shutdown.
Use an `async_sessionmaker(container.engine, expire_on_commit=False)` for a new P2/P3 repository;
do not create another database or Redis client per request.

`GET /health` checks PostgreSQL and Redis and returns HTTP 503 if either check fails. A successful
health response does not assert that P2/P3 accounting, RabbitMQ consumption, or frontend routing
has been implemented.

## Python interfaces for P2 and P3

```python
from billing_service.periods import compute_period
from billing_service.policy.models import BillingPolicy, parse_policy
from billing_service.policy.loader import PolicyManager, PolicyLoadError
from billing_service.subscriptions import SubscriptionService
from billing_service.persistence.models import Base, Subscription, MemberCap, PolicyVersion, IntegrationEvent
from billing_service.persistence.repositories import (
    SubscriptionsRepository,
    MemberCapsRepository,
    PolicyVersionsRepository,
    IntegrationEventsRepository,
)
from billing_service.telemetry import EventRecorder
from billing_service.redis_keys import quota, member, members_pattern
```

- `compute_period(anchor_day, timezone, now)` returns `(period_key, start, next_reset_at)`.
  `now` must be timezone-aware. Boundaries are local midnight in the named IANA timezone;
  the interval is `[start, next_reset_at)`. The key is the local start date. For calendar-month
  policy, pass anchor day 1. A clipped February boundary does not change the original anchor.
- `container.policies.current` returns the validated, immutable `BillingPolicy`. Read its
  `version`, `plans[plan_name]["AI_REQUEST"].quota`, `weights`, and `policy` fields. Preserve the
  relevant policy version on reservations and settlements. Do not mutate the policy object.
- `await container.subscriptions.get_or_create_subscription(workspace_id)` returns the current
  subscription and atomically activates any due pending plan. New workspaces use the default
  plan, configured default timezone, and today's local day as their subscription anchor.
- `container.subscriptions.period(subscription, now=None)` applies the active reset policy.
  Omit `now` for admission; pass the event's `startedAt` only when P3 must recover a period for
  a settlement without a reservation.
- `container.subscriptions.limit(subscription)` returns the configured token quota. Unknown
  plans fail explicitly rather than silently granting a different plan.
- `await container.balances.change_plan(workspace_id, plan_name)` is the coordinated plan-change
  path. Upgrades apply immediately; downgrades are scheduled at the next reset. Selecting the
  current plan cancels a pending downgrade. The subscription anchor remains unchanged.

All repositories accept `async_sessionmaker[AsyncSession]` in their constructor. Methods are async:

| Repository | Methods |
| --- | --- |
| `SubscriptionsRepository` | `get(workspace_id)`, `get_or_create(workspace_id, plan_name, anchor_day, timezone)`, `list_all()`, `activate_due(workspace_id, now)`, `change_plan(workspace_id, plan_name, quotas, now, reset_anchor)`, `update_plan(workspace_id, plan_name, pending_plan_name=None, pending_effective_at=None)` |
| `MemberCapsRepository` | `get(workspace_id, user_id)`, `overrides(workspace_id)`, `set(workspace_id, user_id, cap)` |
| `PolicyVersionsRepository` | `store(policy, source)` |
| `IntegrationEventsRepository` | `insert(event)`, `query(request_id=None, trace_id=None)`, `purge_before(cutoff)` |

For caps, `user_id=None` means the workspace default. A numeric individual value, including 0,
overrides the default. `set(..., cap=None)` removes that override. `overrides()` returns only
individual values as `dict[UUID, int]`. P2 must resolve an individual override first, then the
workspace default, then unlimited. An unlimited cached cap is the empty string.

Repository mutation methods are lower-level building blocks. Ordinary application code must use
the coordinated balance service for cap and plan changes so database and Redis synchronization
are performed together. `update_plan` exists for controlled setup and internal maintenance; it
does not synchronize Redis. Both pending-plan fields must be supplied together.

## Policy loading and refresh

`PolicyManager.start()` loads and validates the policy. `reload()` reloads the selected source;
`close()` stops listeners. Source selection is `POLICY_SOURCE=file|nacos`. The Nacos source uses
data ID `billing.yaml`, group `LITETASK`, an SDK listener, and polling recovery. File mode exposes
`POST /internal/v1/admin/policy/reload`.

Each accepted change is persisted in `policy_versions` before becoming active. Reusing an existing
version with different content is rejected. Invalid updates keep the existing policy. A validated
snapshot is saved locally; Nacos startup failure can use that snapshot. With neither a valid
remote policy nor a usable snapshot, startup fails.

Existing quota and member-cap caches are refreshed after a policy change and by a periodic repair
task. Refresh updates settings only and preserves existing `used` and `held` counters. Failed
cache synchronization is logged and retried by that task. The policy snapshot directory must be
persistent in the deployment.

## Database ownership and migration chain

The P1 migration is `0001_core`; P2 must set `0002_reservations.down_revision = "0001_core"` and
P3 must set `0003_ledger.down_revision = "0002_reservations"`. Extend the chain; do not replace P1's
migration or create a separate Alembic base.

| Table | P1 representation |
| --- | --- |
| `subscriptions` | UUID workspace primary key, current plan, anchor day, timezone, pending plan and effective timestamp, creation/update timestamps |
| `member_caps` | Composite key `(workspace_id, subject)`; `subject="default"` for the default or the lowercase user UUID for an individual; integer cap |
| `policy_versions` | Immutable version primary key, full JSONB document, source, creation timestamp |
| `integration_events` | Shared event fields from specification section 5, with request/time and trace/time indexes |

Database timestamps use timezone-aware PostgreSQL timestamps. The first migration enforces valid
anchor days, nonnegative caps, complete pending-plan pairs, and allowed telemetry outcomes.
Subscription creation uses `ON CONFLICT` to avoid duplicate first-access rows. Due activation and
plan changes read and update the subscription under a database row lock.

## Redis ownership and required P2 coordination

Use the literal workspace hash tag in every key: `billing:{workspace-uuid}:...`.

| Key or field | Ownership |
| --- | --- |
| `billing:{ws}:q:{periodKey}` creation | P2's atomic first admission only |
| `q.limit` on an existing key | P1 configuration/plan synchronization |
| `q.used`, `q.held` | P2/P3 accounting; P1 reads but never resets or increments them |
| `billing:{ws}:m:{userId}:{periodKey}` `cap` | P1 cap changes and synchronization; P2 supplies the resolved initial cap |
| Member `used`, `held` | P2/P3 accounting; preserved by P1 |
| Reservation, request-idempotency, and settlement keys | P2/P3 |

Overview and members queries do not initialize quota keys. Overview reads an existing current
quota hash, or computes a display value from the plan and previous-period debt without writing
new quota counters. Individual cap updates may create a cap-only member hash; P2 must still
initialize missing `used` and `held` fields safely. Current-period member hashes expire 40 days
after the period end.

P1 serializes workspace setting changes with the Redis lock
`billing:{ws}:config-sync` (60-second lease, 5-second acquisition timeout, guarded work bounded to
50 seconds). **P2 must use this same lock around reading the effective policy/subscription/caps
and initializing those settings in Redis.** Acquire the lock before reading the values used for
initialization. Otherwise an admission can initialize a member with an obsolete default cap
after P1 finishes refreshing existing hashes. Hold the lock through the atomic initialization,
then release it; keep the actual quota check and hold mutation atomic in Lua as specified.
Do not replace or delete another client's lock token. Renew safely or abort if an operation
cannot complete within its lease.

This lock coordinates initialization and settings changes. It does not replace P2's Lua
atomicity for concurrent quota consumption. Existing accounting operations must preserve `cap`
and `limit` when they update `used` or `held`.

If the previous-period Redis key is missing, the absence does not prove that no debt existed.
P1 cannot reconstruct lost or expired accounting counters from an unimplemented ledger. P3 must
provide ledger recovery/reconciliation before that failure mode can be considered complete.
Do not present this P1-only behavior as a validated accounting recovery path.

## Frontend APIs and fixtures

The P6-owned gateway route is `/api/v1/billing/**`. Billing trusts gateway identity headers only
when `X-Auth-Source` is `gateway`, then checks membership/administration with core-service. The
deployment must not expose billing's internal routes directly to untrusted callers.

| Method and path | Access |
| --- | --- |
| `GET /api/v1/billing/workspaces/{workspaceId}/overview` | Workspace member |
| `GET /api/v1/billing/workspaces/{workspaceId}/members` | OWNER or ADMIN |
| `PUT /api/v1/billing/workspaces/{workspaceId}/member-caps/{userId}` | OWNER or ADMIN; ADMIN cannot change OWNER's cap |
| `PUT /api/v1/billing/workspaces/{workspaceId}/member-caps/default` | OWNER or ADMIN |

Successful bodies are the section 3.3 business objects, without the Java core response wrapper.
The members list is sorted by descending `used`, limited to 500, and excludes users with neither
period usage nor an individual override. P6 supplements missing users from core's member list.
Core returns a paginated, wrapped member list; billing checks every required page when validating
a cap target. Member identification uses `userId`, not the membership record's `id`.

Producer examples are in `backend/contracts/fixtures/billing_overview`, `billing_members`,
`billing_member_caps`, and `billing_default_cap`. A `request.json` contains HTTP metadata and an
optional `body`; send only that `body` as the JSON request payload. A `response.json` is the HTTP
200 response body. Overview provides `member.json`, `admin.json`, `overdrawn.json`,
`unlimited.json`, and `empty.json`. These are independent scenarios. Overview has the same
response fields for members and administrators; role-based UI access comes from core.
The other examples assume an authorized administrator. All IDs are test data.

Cap payloads must contain exactly `cap`, whose value is a nonnegative integer or null. Clearing
an individual override returns the effective fallback cap and its source. No endpoint returns
currency costs.

The internal plan-management endpoint is
`PUT /internal/v1/admin/subscriptions/{workspaceId}` with `{"planName":"pro"}`. It returns
`workspaceId`, `planName`, `anchorDay`, `timezone`, `pendingPlanName`, and `pendingEffectiveAt`.
It changes the plan only; anchor day and timezone are not editable through this route.

## Telemetry interface

Call `container.events.record(point, outcome, trace_id, detail, request_id=None,
reservation_id=None, workspace_id=None, user_id=None, latency_ms=None)` without awaiting it.
Recording emits a structured JSON log and enqueues a best-effort database write. A failed write
is logged without retry or propagation to business code. The queue is bounded; under overload,
the structured log remains available even if the database copy is dropped. Shutdown drains
with a bounded timeout. `run_cleanup()` removes events older than 90 days once daily.

P1 emits `billing.policy_change` and `billing.permission_check`. P2/P3 use the same recorder for
their own points and must supply the required details from section 5. Never include raw user
questions or credentials; the recorder also redacts known sensitive fields defensively.

`GET /internal/v1/debug/events?request_id=...` or `?trace_id=...` returns `{"items":[...]}` ordered
by occurrence time and ID. Event objects use the database field names in section 5, including
`occurred_at`, `request_id`, and `trace_id`. These internal debug routes require network isolation.

## Validation and remaining owners

Run `pytest`, `ruff check .`, and `mypy` from `backend/billing-service`. The actual PostgreSQL
repository tests require `BILLING_TEST_DATABASE_URL`; they create and drop a unique test schema
and run migration upgrade/downgrade. Use a dedicated disposable test database with schema-create
permission. Skipped database tests are not evidence that persistence has passed integration.

P2 still owns admission, extension, release, confirmation, reservations, expiry, and the atomic
Lua scripts. P3 still owns usage-event consumption, settlement, ledger entries, payer selection,
deduplication, and reconciliation. P4/P5 own the orchestrator integrations. P6 owns the gateway
route and frontend. None of those implementations is supplied by this P1 handoff.
