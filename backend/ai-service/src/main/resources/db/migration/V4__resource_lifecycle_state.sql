-- R6 lifecycle consistency for the recoverable-delete feature
-- (planned/litetask-30-day-delete-retention-vibe-coding-plan.md §4.8 / §10.3 / §10.6, task card F).
--
-- ai-service consumes Core's lifecycle events (issue.deleted / issue.restored / *.purged, and the
-- future project.*/workspace.* variants) published on work.event.exchange. They carry
-- lifecycleVersion (post-operation per-row version) and operation (DELETED/RESTORED/PURGED). This
-- table records the latest lifecycle state ai-service has APPLIED per (resourceType, resourceId), so:
--   * out-of-order events are ignored (only an event whose lifecycleVersion > the stored one is
--     applied - plan §10.3 "消费者只接受比当前 lifecycle_version 更大的事件");
--   * the RAG index path can refuse to (re)write vectors for a source whose scope is no longer
--     ACTIVE, so a stale async index job that completes AFTER a delete cannot revive deleted
--     vectors (plan §10.3 "Index 写入前再次检查版本和 ACTIVE 状态").
--
-- Schema is explicitly rag.* (NOT ai.*): ai-service's Flyway config sets `schemas: ai`, but every
-- existing RAG migration uses the fully-qualified rag.* table name (rag.rag_records,
-- rag.rag_index_jobs, rag.consumed_events - see V2/V3). This table follows that convention so the
-- RAG maintenance boundary stays in one schema; do NOT write ai.resource_lifecycle_state.

CREATE TABLE IF NOT EXISTS rag.resource_lifecycle_state (
    -- Normalized to uppercase enum form: ISSUE / PROJECT / WORKSPACE (the lifecycle payload's
    -- resourceType is "Issue"/"Project"/"Workspace"; the consumer upper-cases it before storing).
    resource_type     VARCHAR(32)  NOT NULL,
    resource_id       UUID         NOT NULL,
    workspace_id      UUID,
    project_id        UUID,
    -- The post-operation version from the lifecycle event that last updated this row. A consumer
    -- only accepts an event whose lifecycleVersion is strictly greater than this.
    lifecycle_version BIGINT       NOT NULL,
    -- ACTIVE (restored) / DELETED (soft-deleted) / PURGED (physically purged).
    state             VARCHAR(16)  NOT NULL,
    updated_at        TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (resource_type, resource_id)
);

-- The PK covers index-guard point lookups. Operational metadata cleanup uses independent TTLs and
-- bounded deletes, so give both scans an ordered cutoff index. The job index is partial because
-- STARTED/FAILED jobs must remain available to the retry compensator regardless of age.
CREATE INDEX IF NOT EXISTS idx_resource_lifecycle_state_updated
    ON rag.resource_lifecycle_state(updated_at);

CREATE INDEX IF NOT EXISTS idx_rag_index_jobs_terminal_updated
    ON rag.rag_index_jobs(updated_at)
    WHERE status IN ('INDEXED', 'DEAD');
