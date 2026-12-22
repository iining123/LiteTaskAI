-- V7: Durable object-cleanup task queue for the 30-day retention purge
-- (plan §4.7 / §9.5, task card E).
--
-- Stores ONE cleanup task per S3 object (bucket, object_key) so ObjectCleanupJob can delete the
-- object AFTER the 30-day restore window, OUTSIDE any DB transaction, with multi-instance claiming
-- (FOR UPDATE SKIP LOCKED), lease-timeout recovery, exponential backoff and a terminal DEAD state.
--
-- Lifecycle (plan §4.7 state machine, extended with a CONFLICT terminal state for the active-binding
-- guard in §9.5):
--   PENDING -> PROCESSING -> COMPLETED            (object deleted + metadata hard-purged)
--                       \-> FAILED  -> (due) PENDING/PROCESSING   (retry with exponential backoff)
--                       \-> DEAD                                 (max retries exhausted; alert)
--                       \-> CONFLICT                             (an active file_binding still references
--                                                                the object; forbid deletion + alert)
--
-- Claimable = (status IN (PENDING, FAILED) AND (next_retry_at IS NULL OR next_retry_at <= now))
--          OR (status = PROCESSING AND lease_until <= now)     <- lease-timeout recovery
-- COMPLETED / DEAD / CONFLICT are never re-claimed.
--
-- Columns are TIMESTAMPTZ (like the V6 retention fields, intentionally unlike the legacy timezone-less
-- TIMESTAMP audit columns): lease / backoff / retry comparisons must be timezone-stable so the claim
-- scan's `next_retry_at <= now()` and `lease_until <= now()` are correct regardless of the JDBC session
-- timezone. created_at / updated_at are also TIMESTAMPTZ here for the same reason (the task is fully
-- managed by raw SQL in ObjectCleanupMapper, not by the MyBatis audit auto-fill, so they do not need to
-- match the legacy LocalDateTime audit columns).

CREATE TABLE IF NOT EXISTS infra.object_cleanup_tasks (
    id            UUID          PRIMARY KEY,
    -- The file_assets.id this task was enqueued for. Nullable: a parent aggregate purge event
    -- (issue/project/workspace.purged) may only know bucket + object_key. All claim/delete logic keys
    -- off (bucket, object_key); file_id is an audit hint only.
    file_id       UUID          NULL,
    bucket        VARCHAR(128)  NOT NULL,
    object_key    VARCHAR(1024) NOT NULL,
    reason        VARCHAR(64)   NOT NULL,    -- e.g. FILE_EXPIRED, DOCUMENT_EXPIRED, ISSUE_PURGED, ...
    status        VARCHAR(32)   NOT NULL,    -- PENDING | PROCESSING | FAILED | DEAD | COMPLETED | CONFLICT
    retry_count   INT           NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMPTZ   NULL,        -- NULL = immediately due (PENDING); set on FAILED for backoff
    lease_until   TIMESTAMPTZ   NULL,        -- set when PROCESSING; reclaimable once lease expires
    last_error    VARCHAR(1000) NULL,        -- redacted, credential-free error summary
    completed_at  TIMESTAMPTZ   NULL,
    created_at    TIMESTAMPTZ   NOT NULL,
    updated_at    TIMESTAMPTZ   NOT NULL
);

-- Dedup (plan §9.4 / task card E #6): one task per object. A second enqueue for the same
-- (bucket, object_key) is a no-op (ON CONFLICT DO NOTHING in ObjectCleanupMapper.insertIgnoreOnConflict),
-- so duplicate purge events never create duplicate work. This is the database-level second line of
-- idempotency after the consumer's consumed_events ledger.
CREATE UNIQUE INDEX IF NOT EXISTS uniq_object_cleanup_object
    ON infra.object_cleanup_tasks (bucket, object_key);

-- The claim scan (task card E #2): WHERE status IN (PENDING, FAILED) AND (next_retry_at IS NULL OR
-- next_retry_at <= now) OR status = PROCESSING AND lease_until <= now, ORDER BY next_retry_at NULLS
-- FIRST, created_at. This composite index serves that scan and the backlog GROUP BY status query.
CREATE INDEX IF NOT EXISTS idx_object_cleanup_retry
    ON infra.object_cleanup_tasks (status, next_retry_at, created_at);
