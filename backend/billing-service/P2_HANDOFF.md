# P2 quota handoff for frozen billing specification v1.0

## Scope and integration

P2 supplies admit/extend/release/confirm HTTP validation, reservation persistence, expiry
recovery, ensure_period and atomic Lua settlement. P3 owns ledger writes, payer selection,
weighted amounts, OVERAGE_CARRY audit entries and reconciliation.

P3 initialization:
`await container.quota.ensure_period(workspace_id, user_id, period_key)`
period_key is the local cycle start returned by P1's period function; omitted means current.
Settings are read under the shared config-sync lock. Existing settings/counters are preserved.
Initial team debt is max(0, previous.used - previous.limit); held is excluded. Personal debt
never carries. Full Redis loss still requires ledger recovery, not blind initialization.

P3 settlement:
`await container.quota.scripts.settle(workspace_id, user_id, request_id, period_key,
reservation_id, billable_tokens, charge=True, current_period_key=None)`

One Lua operation releases holds, charges usage, and (under carry_over only) adds the old
cycle's incremental overage to the existing current team counter. It never initializes
missing current-cycle counters. No overdraft cap truncates carried debt; invoice disables
carry. Current member usage is untouched. Returns exactly duplicate, billableTokens,
releasedTokens, carriedTokens, carryPeriodKey. Repeat calls return the original amounts
and carry destination with duplicate=true. The settled JSON stores the original result
and immutable parameter identity. Missing counters produce 50302; reservation identity
mismatch produces 40001.

P3 commits the ledger before settle, then records OVERAGE_CARRY using the returned carry
amount (unique request_id/entry_type), and calls
`await container.quota.repository.status(reservation_id, "SETTLED")`.
HELD, RELEASED and EXPIRED can all transition to SETTLED; cleanup cannot undo SETTLED.

P3 installs async `container.quota.confirm_handler(body, trace_id)`, returning ledgerEntryId.
P2 only accepts capabilities configured in billing.yaml; quantity is in that capability's
unit (AI_REQUEST = billable tokens). Unknown capability is 40001. A valid request before
handler integration is 50301, as explicitly required by v1.0. P3 supplies CONFIRM ledger
entries, request-id idempotency, reservation/current-cycle selection and recovery.

## Admission and recovery

Only ALLOW is cached in req:{requestId}, as JSON response plus canonical request parameters.
DENY leaves no admission cache; the same request ID may be approved after an administrator
raises the cap. Changed approved-request parameters return 40001 with fields.path=requestId.
An expired admission cache hitting SQL request_id uniqueness compensates only the newly
created reservation and returns 40001. Other database failures are dependency failures.

Admission uses a 900ms processing budget (including lock acquisition) and a bounded lock
release/compensation allowance below the 1000ms contract. Lock acquisition waits at most
one second. A Redis-side absolute deadline rejects delayed admission commands before they
freeze tokens. Cancellation/SQL failure invokes an atomic abort for this invocation's own
reservation, never a duplicate's original reservation. If Redis is unavailable during
compensation, the persistent recovery journal remains the fallback; network outages cannot
provide a hard wall-clock guarantee for distributed cleanup.

Only the documented internal keys are used: pending, extend:{reservationId}:{seq},
op:{requestId}, plus the standard period/member/reservation/req/settled keys. All are
workspace hash-tagged. Recovery journal updates are atomic with holds/extensions. The
60-second worker repairs interrupted SQL persistence and reclaims expired holds.

## Validation

Run pytest, ruff check ., mypy. CI repeats quota cases against real Redis, and PostgreSQL
tests use isolated schemas and the P1 -> P2 Alembic chain. Tests cover the frozen v1.0
carry scenarios, repeated settlement, DENY retry, immutable parameters, unique conflicts,
config/request lock timeouts, slow database compensation, confirm validation and P3 status
updates, alongside existing P2 acceptance and P1 handoff tests.

P1 owns the remaining read-only balance-preview formula change excluding held. P4 owns
checking duplicate clientRequestId before calling admit. Neither module is changed here.
