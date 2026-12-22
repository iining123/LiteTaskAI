-- M12 follow-up: make RAG indexing failures recoverable.
--
-- rag_index_jobs gains a job_type (INDEX vs DELETE) so the retry compensator knows which
-- RagIndexService method to re-run, a retry_count so retries are bounded, and a context JSONB
-- holding whatever extra parameters a retry needs. This makes the compensator self-contained: a
-- FAILED job can be retried without re-resolving cross-service context (and without depending on
-- infra/core being reachable at retry time).
--
-- context JSONB contents by source type:
--   Issue    -> {"actorId": "..."}            (original indexing user, restored to MDC on retry)
--   Comment  -> {"issueId": "...", "actorId": "..."}
--   Document -> {"bucket": "...", "objectKey": "...", "filename": "...", "contentType": "..."}
--   Delete   -> (null)                         (delete-by-source needs no actor / extra params)
-- actorId is stored for Issue/Comment because their retry callbacks into core-service via
-- AiCoreClient require a userId (X-User-Id header); the scheduled compensator thread has empty
-- MDC, so it restores userId from this field before re-running.

ALTER TABLE rag.rag_index_jobs
    ADD COLUMN IF NOT EXISTS job_type VARCHAR(16) NOT NULL DEFAULT 'INDEX';

ALTER TABLE rag.rag_index_jobs
    ADD COLUMN IF NOT EXISTS retry_count INT NOT NULL DEFAULT 0;

ALTER TABLE rag.rag_index_jobs
    ADD COLUMN IF NOT EXISTS context JSONB;

-- Retry compensator scans FAILED (and stuck-STARTED) jobs, bounded by retry_count.
CREATE INDEX IF NOT EXISTS idx_rag_index_jobs_retry
    ON rag.rag_index_jobs(status, retry_count, updated_at);
