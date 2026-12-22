# P4 billing integration handoff

## Scope

- HTTP billing provider: admit, release and extend (extend is reserved, not used by the execution loop).
- Propagate quota denial codes and partial grants. Fail open on permitted billing failures and record E1-E3.
- Workspace concurrent-request limit of 10, including admission-failure and terminal cleanup.
- Preserve shared reservations when concurrent admission loses the database race.
- Persist request IDs using the same user-scoped uuid5 supplied to billing. Recover primary-key races only after verifying the same idempotency key.
- Start the existing background jobs so outbox delivery and cleanup run.
- Pin LiteLLM 1.105.0 and include mcp because newer unbounded installation broke tool-enabled calls locally.
- Request fixtures and a baseline authenticated end-to-end script are included.

## Configuration

Default hold and request token budget: 100000. Workspace concurrency: 10. HTTP timeout: 1500 ms. HTTP provider has no hard dependency on billing health. Setting billing back to noop is the rollback option. Local experimental agent budgets, longer downstream timeouts, MinIO image replacement and the local RAG address override are not part of this commit.

## Verification on 4 November 2026

- Base orchestrator suite after ID fix: 286 passed, 59 skipped.
- ID regression, PostgreSQL admission and P4 tests against dedicated PostgreSQL: 29 passed.
- P4/reporting/statistics tests against dedicated PostgreSQL before the ID fix: 79 passed.
- Billing suite with dedicated PostgreSQL and Redis: 416 passed, 3 skipped.
- Exact staged snapshot using default configuration and dedicated PostgreSQL: 336 passed, 9 skipped.
- Mypy: 108 source files pass. Test groups overlap and must not be added together.
- Database migrations: orchestrator 0004_billing_usage, billing 0003_ledger.
- Real P4 HTTP smoke: admit allowed, duplicate admit reused its reservation, repeated release succeeded. Used an isolated synthetic workspace with no model calls.
- Real authenticated user flow after the fix: request cc967515-9c9d-599e-844c-7910ec74c42b completed. Seven model calls totalled 18665 tokens. Outbox publication succeeded. Billing reservation became SETTLED, with a CUSTOMER SETTLE ledger entry of 18665 tokens. Request IDs match in both services.

## Known historical test incident

The earlier request 0c6b39cf-b457-4aca-98b6-19f9736a94c6 completed with 18392 tokens but billing rejected it because the admission ID differed. Its reservation r_3637fc4f3d024992ac339e850134f5fd remained HELD at the last check. Its event is not settled. Do not rewrite IDs or delete its records to hide the incident. Review and compensate separately, including the DLQ and any hold expiration. The new successful request does not repair this historical incident.

## P6 integration

P6 may integrate against the current billing branch plus this commit. Verify overview balances and usage statistics independently. The demo workspace currently includes the historical 100000-token hold, so available balance is not simply quota minus successful usage. Test ordinary-member/admin permissions, workspace timezone, refresh and error codes 40201/40203/42902.

## Remaining acceptance

- P6 browser flow and permissions.
- Real five-minute MQ interruption, billing fail-open recovery, cancellation and stale recovery.
- Cross-period carry and Nacos end-to-end changes.
- Historical rejected-event compensation.

The baseline e2e_billing.sh/e2e_billing.py requires an authenticated test member token and an isolated workspace; never commit tokens. For the established compose project, prefer BILLING_COMPOSE_FILE plus a project-name environment setting to avoid creating a second stack. No claim that all acceptance scenarios passed.
