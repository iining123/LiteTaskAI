-- V5: Async export job tracking.
--
-- infra-service owns the export lifecycle (create / status / download) but NOT the issue data —
-- core-service consumes export.issues.requested, streams the file, uploads it to the exports bucket,
-- and publishes export.issues.completed / .failed, which infra consumes to update these rows.
-- Keeping the file location here (bucket + object_key) lets the download endpoint stream directly
-- from object storage without a file_assets join.
CREATE TABLE IF NOT EXISTS infra.export_jobs (
    id UUID PRIMARY KEY,
    workspace_id UUID NOT NULL,
    project_id UUID NOT NULL,
    requester_id UUID NOT NULL,
    export_type VARCHAR(64) NOT NULL,          -- ISSUES
    format VARCHAR(32) NOT NULL,               -- CSV | XLSX
    filters_json JSONB,                        -- snapshot of the filters applied at request time
    status VARCHAR(32) NOT NULL,               -- QUEUED | RUNNING | SUCCESS | FAILED | CANCELLED
    progress INT NOT NULL DEFAULT 0,
    total_rows BIGINT,
    exported_rows BIGINT NOT NULL DEFAULT 0,
    file_id UUID,                              -- id core generated for the uploaded object
    bucket VARCHAR(128),
    object_key VARCHAR(512),
    filename VARCHAR(255),
    size_bytes BIGINT,                         -- uploaded object size, reported by core on completion
    error_message TEXT,
    created_at TIMESTAMP NOT NULL,
    started_at TIMESTAMP,
    finished_at TIMESTAMP,
    updated_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_export_jobs_requester ON infra.export_jobs(requester_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_export_jobs_status ON infra.export_jobs(status, created_at);
