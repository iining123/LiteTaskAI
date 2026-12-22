-- V6: Retention lifecycle fields for Infra File / Document (Expand phase, Release A).
--
-- Adds the soft-delete retention columns the 30-day recoverable-delete feature needs on the three
-- infra tables that carry user content (see planned/litetask-30-day-delete-retention-vibe-coding-plan.md
-- §4.2):
--   infra.file_assets, infra.file_bindings, infra.project_documents
--
-- This is the Expand release: it ONLY adds the new columns, a consistency CHECK constraint, and the
-- partial index the future object-cleanup job will scan. It does NOT drop or stop using the legacy
-- boolean `deleted` column - business reads/writes still go through `deleted` until the Contract
-- release. No Service / Mapper / Entity is changed by this migration apart from the new columns.
--
-- Columns (TIMESTAMPTZ, intentionally unlike the legacy timezone-less TIMESTAMP created_at /
-- updated_at audit columns): retention timestamps must be timezone-stable so the future purge job's
-- `purge_after <= now()` comparison is correct regardless of the JDBC session timezone.
--   deleted_at        when the row was soft-deleted (NULL = active)
--   deleted_by        UUID of the user who deleted it; NULL for backfilled / system deletes
--   purge_after       deleted_at + retention period; the object-cleanup deadline (NULL = active)
--   lifecycle_version monotonic per-row version bumped on each delete/restore (0 = never touched)
--
-- Existing rows get deleted_at/purge_after/deleted_by = NULL and lifecycle_version = 0 (active).
-- Legacy `deleted = true` rows are backfilled (section 4): deleted_at is stamped at migration time
-- and purge_after is reset to a fresh 30-day window so no historical soft-delete loses its object
-- early. deleted_by stays NULL; lifecycle_version becomes 1.
--
-- Idempotent where PostgreSQL syntax allows. The CHECK constraint is added plainly: Flyway runs
-- this script exactly once in one transaction.

-- ---- 1. New columns ----------------------------------------------------------------

ALTER TABLE infra.file_assets
    ADD COLUMN IF NOT EXISTS deleted_at        TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS deleted_by        UUID NULL,
    ADD COLUMN IF NOT EXISTS purge_after       TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS lifecycle_version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE infra.file_bindings
    ADD COLUMN IF NOT EXISTS deleted_at        TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS deleted_by        UUID NULL,
    ADD COLUMN IF NOT EXISTS purge_after       TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS lifecycle_version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE infra.project_documents
    ADD COLUMN IF NOT EXISTS deleted_at        TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS deleted_by        UUID NULL,
    ADD COLUMN IF NOT EXISTS purge_after       TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS lifecycle_version BIGINT NOT NULL DEFAULT 0;

-- ---- 2. Consistency CHECK constraint -----------------------------------------------
-- A row is either fully active (both timestamps NULL) or fully soft-deleted (both set, with
-- purge_after no earlier than deleted_at). Added before the backfill: at that point every row still
-- has both timestamps NULL (active), so validation passes; the backfill UPDATE below sets both
-- timestamps in one statement, keeping every row valid.

ALTER TABLE infra.file_assets
    ADD CONSTRAINT ck_file_assets_retention CHECK (
        (deleted_at IS NULL AND purge_after IS NULL)
        OR
        (deleted_at IS NOT NULL AND purge_after IS NOT NULL AND purge_after >= deleted_at)
    );

ALTER TABLE infra.file_bindings
    ADD CONSTRAINT ck_file_bindings_retention CHECK (
        (deleted_at IS NULL AND purge_after IS NULL)
        OR
        (deleted_at IS NOT NULL AND purge_after IS NOT NULL AND purge_after >= deleted_at)
    );

ALTER TABLE infra.project_documents
    ADD CONSTRAINT ck_project_documents_retention CHECK (
        (deleted_at IS NULL AND purge_after IS NULL)
        OR
        (deleted_at IS NOT NULL AND purge_after IS NOT NULL AND purge_after >= deleted_at)
    );

-- ---- 3. Partial indexes ------------------------------------------------------------
-- purge_due: the future ObjectCleanupJob scans `WHERE deleted_at IS NOT NULL AND purge_after <=
-- now() ORDER BY purge_after, id`; this partial index serves that scan and stays small.

CREATE INDEX IF NOT EXISTS idx_file_assets_purge_due
    ON infra.file_assets (purge_after, id)
    WHERE deleted_at IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_file_bindings_purge_due
    ON infra.file_bindings (purge_after, id)
    WHERE deleted_at IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_project_documents_purge_due
    ON infra.project_documents (purge_after, id)
    WHERE deleted_at IS NOT NULL;

-- ---- 4. Backfill legacy `deleted = true` rows --------------------------------------
-- All three infra tables carry the legacy boolean `deleted` column, so each is backfilled. now() is
-- the transaction timestamp; within this single Flyway transaction every call returns the same
-- instant, so every backfilled row gets deleted_at and purge_after = deleted_at + exactly 30 days.
-- The `deleted_at IS NULL` guard makes the UPDATE idempotent and never touches rows already managed
-- by the new delete path.

UPDATE infra.file_assets
SET deleted_at        = now(),
    purge_after       = now() + INTERVAL '30 days',
    lifecycle_version = 1
WHERE deleted = true AND deleted_at IS NULL;

UPDATE infra.file_bindings
SET deleted_at        = now(),
    purge_after       = now() + INTERVAL '30 days',
    lifecycle_version = 1
WHERE deleted = true AND deleted_at IS NULL;

UPDATE infra.project_documents
SET deleted_at        = now(),
    purge_after       = now() + INTERVAL '30 days',
    lifecycle_version = 1
WHERE deleted = true AND deleted_at IS NULL;
