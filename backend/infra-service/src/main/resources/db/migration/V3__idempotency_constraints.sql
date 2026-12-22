-- V3: DB-level idempotency defenses against concurrent duplicate event processing.
--
-- Review feedback P1: the check-then-act flow on consumed_events (read -> execute side effect ->
-- mark) is not atomic across consumer instances / redeliveries. Two instances can both observe
-- "not consumed", both execute the side effect, and only the second then hits a PK conflict on
-- consumed_events. These unique constraints turn duplicate side effects into atomic no-ops so the
-- application-layer check is an optimization, not the only line of defense.

-- A given (event, receiver, type) notification is produced at most once. event_id is nullable;
-- Postgres treats NULLs as distinct in a unique index, so manually-created notifications without an
-- eventId are not constrained (MQ-sourced notifications always carry an eventId).
CREATE UNIQUE INDEX IF NOT EXISTS uniq_notifications_dedup
    ON infra.notifications (event_id, receiver_id, type);

-- At most one SUCCESS email log per event. FAILED rows remain unlimited so every retry attempt is
-- auditable. The partial index (status = 'SUCCESS') is the ON CONFLICT arbiter.
CREATE UNIQUE INDEX IF NOT EXISTS uniq_email_logs_success
    ON infra.email_logs (event_id) WHERE status = 'SUCCESS';
