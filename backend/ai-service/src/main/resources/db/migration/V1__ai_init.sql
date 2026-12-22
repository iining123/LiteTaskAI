-- M10 ai-service base tables.
-- AI never writes core business tables; it only stores its own conversation history,
-- per-message metadata and per-call usage logs.

CREATE TABLE IF NOT EXISTS ai.ai_conversations (
    id UUID PRIMARY KEY,
    workspace_id UUID,
    project_id UUID,
    issue_id UUID,
    user_id UUID NOT NULL,
    operation VARCHAR(64) NOT NULL,
    title VARCHAR(255),
    metadata_json JSONB,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_ai_conversations_user ON ai.ai_conversations(user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_ai_conversations_project ON ai.ai_conversations(project_id, created_at DESC);

CREATE TABLE IF NOT EXISTS ai.ai_messages (
    id UUID PRIMARY KEY,
    conversation_id UUID NOT NULL,
    role VARCHAR(32) NOT NULL,
    content_digest VARCHAR(64),
    content_length INT NOT NULL DEFAULT 0,
    content TEXT,
    metadata_json JSONB,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_ai_messages_conversation ON ai.ai_messages(conversation_id, created_at);

CREATE TABLE IF NOT EXISTS ai.ai_usage_logs (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    workspace_id UUID,
    project_id UUID,
    conversation_id UUID,
    trace_id VARCHAR(128),
    operation VARCHAR(64) NOT NULL,
    provider VARCHAR(64),
    model VARCHAR(128),
    prompt_tokens INT,
    completion_tokens INT,
    total_tokens INT,
    latency_ms BIGINT,
    success BOOLEAN NOT NULL,
    error_code VARCHAR(64),
    error_message VARCHAR(512),
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_ai_usage_user_day ON ai.ai_usage_logs(user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_ai_usage_operation ON ai.ai_usage_logs(operation, created_at DESC);
