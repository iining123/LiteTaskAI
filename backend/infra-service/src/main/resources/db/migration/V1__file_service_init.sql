-- V1: infra-service file service — file assets, bindings, and project documents

CREATE TABLE IF NOT EXISTS infra.file_assets (
    id UUID PRIMARY KEY,
    workspace_id UUID,
    project_id UUID,
    bucket VARCHAR(128) NOT NULL,
    object_key VARCHAR(1024) NOT NULL,
    original_filename VARCHAR(512) NOT NULL,
    content_type VARCHAR(128),
    size_bytes BIGINT NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    uploaded_by UUID NOT NULL,
    category VARCHAR(32) NOT NULL,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_file_assets_uploaded_by ON infra.file_assets(uploaded_by);
CREATE INDEX IF NOT EXISTS idx_file_assets_ws_proj ON infra.file_assets(workspace_id, project_id);
CREATE INDEX IF NOT EXISTS idx_file_assets_sha256 ON infra.file_assets(sha256);

CREATE TABLE IF NOT EXISTS infra.file_bindings (
    id UUID PRIMARY KEY,
    file_id UUID NOT NULL,
    target_type VARCHAR(32) NOT NULL,   -- ISSUE_ATTACHMENT | PROJECT_DOCUMENT | AVATAR | ICON
    target_id UUID NOT NULL,            -- issueId / projectId / userId
    workspace_id UUID,
    project_id UUID,
    created_by UUID NOT NULL,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_file_bindings_target ON infra.file_bindings(target_type, target_id);
CREATE INDEX IF NOT EXISTS idx_file_bindings_file ON infra.file_bindings(file_id);

CREATE TABLE IF NOT EXISTS infra.project_documents (
    id UUID PRIMARY KEY,
    project_id UUID NOT NULL,
    workspace_id UUID,
    file_asset_id UUID NOT NULL,
    title VARCHAR(512) NOT NULL,
    bucket VARCHAR(128) NOT NULL,
    object_key VARCHAR(1024) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',  -- PENDING | INDEXED | FAILED
    indexed_at TIMESTAMP,
    created_by UUID NOT NULL,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_project_documents_project ON infra.project_documents(project_id);
CREATE INDEX IF NOT EXISTS idx_project_documents_status ON infra.project_documents(status);
