-- M12 RAG vector store + index-job tracking + idempotent-consumption ledger.
--
-- rag.rag_records is the table Spring AI's PgVectorVectorStore owns. It uses the Spring AI
-- id / content / metadata / embedding layout. Business scoping fields (workspaceId / projectId /
-- sourceType / sourceId / chunkIndex / title) live inside the metadata JSONB and are enforced at
-- query time via SearchRequest.filterExpression — there is no business-layer `embedding <=> ?`
-- similarity SQL anywhere in the codebase (see RagRecordMaintenanceRepository for the only
-- maintenance SQL, which is a metadata-scoped DELETE, not a similarity scan).
--
-- schema `rag` and the vector extension are created by infra/postgres/init/00-init.sql.

CREATE TABLE IF NOT EXISTS rag.rag_records (
    id UUID PRIMARY KEY,
    content TEXT NOT NULL,
    metadata JSONB,
    -- 768 dimensions matches the default embedding model (nomic-embed-text, see
    -- LITETASK_AI_EMBEDDING_MODEL and ai-service application.yml). Bumping this dim later
    -- requires re-embedding every row from `content` with the new model — pgvector
    -- accepts `ALTER COLUMN TYPE` only on empty/null columns, and shrinking/growing the
    -- declared dim does NOT convert existing vectors (they live in incompatible vector
    -- spaces). Use a backfill migration (add new column at new dim, re-embed, swap),
    -- never a `DROP COLUMN`.
    embedding VECTOR(768),
    created_at TIMESTAMP NOT NULL DEFAULT now(),
    updated_at TIMESTAMP NOT NULL DEFAULT now()
);

-- HNSW cosine index for the MVP search strategy (10-ish, scoped by metadata filter first).
CREATE INDEX IF NOT EXISTS idx_rag_records_embedding
    ON rag.rag_records USING hnsw (embedding vector_cosine_ops);

-- Maintenance / delete-by-source helper indexes (metadata expression indexes).
CREATE INDEX IF NOT EXISTS idx_rag_records_meta_source
    ON rag.rag_records ((metadata->>'sourceType'), (metadata->>'sourceId'));
CREATE INDEX IF NOT EXISTS idx_rag_records_meta_scope
    ON rag.rag_records ((metadata->>'workspaceId'), (metadata->>'projectId'));

-- Index job lifecycle: STARTED -> INDEXED | FAILED.
CREATE TABLE IF NOT EXISTS rag.rag_index_jobs (
    id UUID PRIMARY KEY,
    event_id UUID,
    workspace_id UUID,
    project_id UUID,
    source_type VARCHAR(32) NOT NULL,
    source_id UUID NOT NULL,
    status VARCHAR(32) NOT NULL,
    chunk_count INT,
    deleted_old_count INT,
    error_code VARCHAR(64),
    error_message VARCHAR(512),
    latency_ms BIGINT,
    created_at TIMESTAMP NOT NULL DEFAULT now(),
    updated_at TIMESTAMP NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_rag_index_jobs_source
    ON rag.rag_index_jobs(source_type, source_id, created_at DESC);

-- Idempotent-consumption ledger mirroring core.consumed_events / infra.consumed_events.
CREATE TABLE IF NOT EXISTS rag.consumed_events (
    event_id UUID NOT NULL,
    consumer_name VARCHAR(128) NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    consumed_at TIMESTAMP NOT NULL,
    PRIMARY KEY (event_id, consumer_name)
);
