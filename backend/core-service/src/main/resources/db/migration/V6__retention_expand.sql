-- V6: Retention lifecycle fields (Expand phase, Release A).
--
-- Adds the soft-delete retention columns that the 30-day recoverable-delete feature needs on the
-- six recoverable core tables (see planned/litetask-30-day-delete-retention-vibe-coding-plan.md §4):
--   core.workspaces, core.projects, core.issues, core.issue_comments,
--   core.issue_states, core.issue_labels
--
-- This is the Expand release: it ONLY adds the new columns, a consistency CHECK constraint, and the
-- partial index the future purge job will scan. It does NOT drop or stop using the legacy boolean
-- `deleted` column - business reads/writes still go through `deleted` until the Contract release.
-- No Service / Mapper / Entity is changed by this migration.
--
-- Columns (TIMESTAMPTZ, intentionally unlike the legacy timezone-less TIMESTAMP created_at /
-- updated_at audit columns): retention timestamps must be timezone-stable so the future purge job's
-- `purge_after <= now()` comparison is correct regardless of the JDBC session timezone.
--   deleted_at        when the row was soft-deleted (NULL = active)
--   deleted_by        UUID of the user who deleted it; NULL for backfilled / system deletes
--   purge_after       deleted_at + retention period; the physical-purge deadline (NULL = active)
--   lifecycle_version monotonic per-row version bumped on each delete/restore (0 = never touched)
--
-- Existing rows get deleted_at/purge_after/deleted_by = NULL and lifecycle_version = 0, which the
-- CHECK constraint accepts as the "active" state. Legacy `deleted = true` rows are then backfilled
-- (section 4 below): deleted_at is stamped at migration time and purge_after is reset to a fresh
-- 30-day window from that instant, so no historical soft-delete is purged early. deleted_by stays
-- NULL because the original deleter is not recoverable from the boolean flag; lifecycle_version
-- becomes 1 (the row has been through one delete).
--
-- Idempotent where PostgreSQL syntax allows (ADD COLUMN IF NOT EXISTS, CREATE INDEX IF NOT EXISTS;
-- the backfill UPDATE only touches rows whose deleted_at is still NULL). The CHECK constraint is
-- added plainly: Flyway runs this script exactly once, inside a single transaction, so a partial
-- application is rolled back wholesale and never re-applied on top of itself.

-- ---- 1. New columns ----------------------------------------------------------------

ALTER TABLE core.workspaces
    ADD COLUMN IF NOT EXISTS deleted_at        TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS deleted_by        UUID NULL,
    ADD COLUMN IF NOT EXISTS purge_after       TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS lifecycle_version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE core.projects
    ADD COLUMN IF NOT EXISTS deleted_at        TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS deleted_by        UUID NULL,
    ADD COLUMN IF NOT EXISTS purge_after       TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS lifecycle_version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE core.issues
    ADD COLUMN IF NOT EXISTS deleted_at        TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS deleted_by        UUID NULL,
    ADD COLUMN IF NOT EXISTS purge_after       TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS lifecycle_version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE core.issue_comments
    ADD COLUMN IF NOT EXISTS deleted_at        TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS deleted_by        UUID NULL,
    ADD COLUMN IF NOT EXISTS purge_after       TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS lifecycle_version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE core.issue_states
    ADD COLUMN IF NOT EXISTS deleted_at        TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS deleted_by        UUID NULL,
    ADD COLUMN IF NOT EXISTS purge_after       TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS lifecycle_version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE core.issue_labels
    ADD COLUMN IF NOT EXISTS deleted_at        TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS deleted_by        UUID NULL,
    ADD COLUMN IF NOT EXISTS purge_after       TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS lifecycle_version BIGINT NOT NULL DEFAULT 0;

-- ---- 2. Consistency CHECK constraint -----------------------------------------------
-- A row is either fully active (both timestamps NULL) or fully soft-deleted (both set, with
-- purge_after no earlier than deleted_at). This catches accidental half-writes and prevents a
-- purge deadline from landing before the delete time. The constraint is added before the backfill:
-- at that point every row still has both timestamps NULL (the active state), so validation passes;
-- the backfill UPDATE below sets both timestamps in one statement, keeping every row valid.

ALTER TABLE core.workspaces
    ADD CONSTRAINT ck_workspaces_retention CHECK (
        (deleted_at IS NULL AND purge_after IS NULL)
        OR
        (deleted_at IS NOT NULL AND purge_after IS NOT NULL AND purge_after >= deleted_at)
    );

ALTER TABLE core.projects
    ADD CONSTRAINT ck_projects_retention CHECK (
        (deleted_at IS NULL AND purge_after IS NULL)
        OR
        (deleted_at IS NOT NULL AND purge_after IS NOT NULL AND purge_after >= deleted_at)
    );

ALTER TABLE core.issues
    ADD CONSTRAINT ck_issues_retention CHECK (
        (deleted_at IS NULL AND purge_after IS NULL)
        OR
        (deleted_at IS NOT NULL AND purge_after IS NOT NULL AND purge_after >= deleted_at)
    );

ALTER TABLE core.issue_comments
    ADD CONSTRAINT ck_issue_comments_retention CHECK (
        (deleted_at IS NULL AND purge_after IS NULL)
        OR
        (deleted_at IS NOT NULL AND purge_after IS NOT NULL AND purge_after >= deleted_at)
    );

ALTER TABLE core.issue_states
    ADD CONSTRAINT ck_issue_states_retention CHECK (
        (deleted_at IS NULL AND purge_after IS NULL)
        OR
        (deleted_at IS NOT NULL AND purge_after IS NOT NULL AND purge_after >= deleted_at)
    );

ALTER TABLE core.issue_labels
    ADD CONSTRAINT ck_issue_labels_retention CHECK (
        (deleted_at IS NULL AND purge_after IS NULL)
        OR
        (deleted_at IS NOT NULL AND purge_after IS NOT NULL AND purge_after >= deleted_at)
    );

-- ---- 3. Partial indexes ------------------------------------------------------------
-- purge_due: the future RetentionPurgeJob scans `WHERE deleted_at IS NOT NULL AND purge_after <=
-- now() ORDER BY purge_after, id`; this partial index serves that scan and stays small because it
-- only indexes soft-deleted rows. issue_states / issue_labels are not soft-deleted today but get the
-- same index for forward compatibility (labels become recoverable in a later release).
--
-- Active-row partial indexes (e.g. idx_issues_project_active WHERE deleted_at IS NULL) are deferred
-- to the Contract release: reads still use `deleted = false` here, so an active partial index would
-- double write cost on paths that cannot use it yet. Adding them now would be speculative; the plan
-- (§4.4) says to verify new queries with EXPLAIN before changing indexes.

CREATE INDEX IF NOT EXISTS idx_workspaces_purge_due
    ON core.workspaces (purge_after, id)
    WHERE deleted_at IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_projects_purge_due
    ON core.projects (purge_after, id)
    WHERE deleted_at IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_issues_purge_due
    ON core.issues (purge_after, id)
    WHERE deleted_at IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_issue_comments_purge_due
    ON core.issue_comments (purge_after, id)
    WHERE deleted_at IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_issue_states_purge_due
    ON core.issue_states (purge_after, id)
    WHERE deleted_at IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_issue_labels_purge_due
    ON core.issue_labels (purge_after, id)
    WHERE deleted_at IS NOT NULL;

-- ---- 4. Backfill legacy `deleted = true` rows --------------------------------------
-- Only the four tables that carry the legacy boolean `deleted` column need backfill. issue_states
-- and issue_labels have no `deleted` column (they are not soft-deleted today), so there is nothing
-- to migrate there - their new columns simply stay at the active defaults.
--
-- now() is the transaction timestamp; within this single Flyway transaction every call returns the
-- same instant, so every backfilled row gets the same deleted_at and purge_after = deleted_at +
-- exactly 30 days. The `deleted_at IS NULL` guard makes the UPDATE idempotent (a re-run would match
-- no rows), and it never touches rows already managed by the new delete path.

UPDATE core.workspaces
SET deleted_at        = now(),
    purge_after       = now() + INTERVAL '30 days',
    lifecycle_version = 1
WHERE deleted = true AND deleted_at IS NULL;

UPDATE core.projects
SET deleted_at        = now(),
    purge_after       = now() + INTERVAL '30 days',
    lifecycle_version = 1
WHERE deleted = true AND deleted_at IS NULL;

UPDATE core.issues
SET deleted_at        = now(),
    purge_after       = now() + INTERVAL '30 days',
    lifecycle_version = 1
WHERE deleted = true AND deleted_at IS NULL;

UPDATE core.issue_comments
SET deleted_at        = now(),
    purge_after       = now() + INTERVAL '30 days',
    lifecycle_version = 1
WHERE deleted = true AND deleted_at IS NULL;
