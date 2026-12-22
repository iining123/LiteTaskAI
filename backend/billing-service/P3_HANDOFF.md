# P3 settlement and reconciliation handoff

## Responsibilities and integration

P3 adds migration `0003_ledger` after P2's reservation migration. `usage_events` stores
the original event and recovery status. `ledger_entries` stores the immutable accounting
decision; a database trigger rejects updates and deletes. The ledger commits before
calling P2's existing settle Lua. Only after carry entries and recovery state commit
does the consumer acknowledge the message.

- P5 -> P3: receiver tests load the six shared `usage_recorded` fixtures directly.
  Each fixture is delivered three times; payer and exactly-once accounting are checked.
- P2 -> P3: P3 directly calls `QuotaScripts.settle`, including current-period carry.
  It does not implement a second settlement Lua script.
- P1 -> P3: P3 uses `SubscriptionService` for subscriptions and period calculation.
- P3 -> P2: container assembly installs `quota.confirm_handler`. CONFIRM uses the same
  durable ledger/recovery path. Quantity is already in the capability's billable unit.

Repeated request IDs reuse the original durable decision, even after a policy change.
Changed parameters under the same request ID are rejected. P3 updates reservation
status only after successful settlement, including late usage on released reservations.
Workspace operations are coordinated across replicas with PostgreSQL advisory locks.
These locks occupy a separate database connection; size the pool for deployed concurrency.

## Runtime and recovery

`MQ_ENABLED=true` enables the durable RabbitMQ consumer with prefetch 10. Invalid
messages go to the DLQ; dependency failures are requeued. Reconnection runs in the
background and does not block HTTP startup. Shutdown cancels the consumer.

Runtime MQ handling accepts and records unknown optional fields, as section 3 requires.
The receiver fixture tests require no unknown fields, so accidental producer contract
changes still fail CI. Unknown termination reasons are platform-funded.

`GET /internal/v1/reports/platform-loss?start=YYYY-MM-DD&end=YYYY-MM-DD`
groups model tokens by UTC date and termination reason. Internal routes retain P1's
service-network access boundary.

Daily reconciliation runs at UTC 17:00. `RECONCILE_FIX=false` reports mismatches;
enable it to repair counters. Manual comparison and recovery:

```sh
python -m billing_service.settlement.cli
python -m billing_service.settlement.cli --fix
```

Reconciliation replays unapplied durable events first, then rebuilds usage, debt and
outstanding holds. WATCH/MULTI avoids overwriting concurrent P2 mutations. Existing
P1 limit/cap fields are preserved. Recovery also restores P2's pending reservation
journal after full Redis loss. B5-B8 use the existing best-effort telemetry recorder.
Use the matching service database and Redis configuration for manual recovery.

## Tests and CI

`test_settlement.py` and `test_settlement_postgres.py` cover producer contracts, strict
types, payer precedence, Decimal rounding, repeated/concurrent delivery, crash injection
before/after Lua, confirm recovery, cancellation after release, late carry, Redis
corruption/loss, append-only enforcement, real MQ delivery and dead-letter routing.
Integration cases run against the Lua emulator and real Redis when URLs are configured.
PostgreSQL tests use P1's isolated schema fixture; Redis cleanup uses generated workspace
keys only. No producer fixtures or P2 settlement tests are weakened or replaced.

Billing CI continues to run all module tests, mypy and Ruff. A RabbitMQ service and
`BILLING_TEST_RABBITMQ_URL` enable the actual communication test. The existing migration
roundtrip test advances its expected head to 0003 and checks the new tables while
retaining its original table/downgrade checks.

Local test dependencies: `docker compose -f compose.test.yml --profile mq up -d`.
`BILLING_TEST_POSTGRES_IMAGE` may select a cached PostgreSQL-compatible image.
Use dedicated BILLING_TEST_DATABASE_URL, BILLING_TEST_REDIS_URL and
BILLING_TEST_RABBITMQ_URL values only. Nacos testing remains owned by P1.

Gateway service discovery, orchestrator multi-replica SSE routing, and P4's whole-system
E2E script remain with their respective owners; P3 does not change those modules.
