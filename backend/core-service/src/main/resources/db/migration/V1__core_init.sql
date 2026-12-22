CREATE TABLE IF NOT EXISTS core.user_profiles (
    user_id UUID PRIMARY KEY,
    display_name VARCHAR(255) NOT NULL,
    avatar_file_id UUID,
    timezone VARCHAR(64),
    locale VARCHAR(32),
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);

CREATE TABLE IF NOT EXISTS core.workspaces (
    id UUID PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    description TEXT,
    owner_id UUID NOT NULL,
    icon_file_id UUID,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);

CREATE TABLE IF NOT EXISTS core.workspace_members (
    id UUID PRIMARY KEY,
    workspace_id UUID NOT NULL,
    user_id UUID NOT NULL,
    role VARCHAR(32) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_workspace_members_uniq ON core.workspace_members(workspace_id, user_id);

CREATE TABLE IF NOT EXISTS core.projects (
    id UUID PRIMARY KEY,
    workspace_id UUID NOT NULL,
    name VARCHAR(255) NOT NULL,
    identifier VARCHAR(32) NOT NULL,
    description TEXT,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    icon_file_id UUID,
    issue_number_counter INT NOT NULL DEFAULT 0,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_projects_identifier ON core.projects(workspace_id, identifier);
CREATE INDEX IF NOT EXISTS idx_projects_workspace ON core.projects(workspace_id);

CREATE TABLE IF NOT EXISTS core.project_members (
    id UUID PRIMARY KEY,
    project_id UUID NOT NULL,
    user_id UUID NOT NULL,
    role VARCHAR(32) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_project_members_uniq ON core.project_members(project_id, user_id);
CREATE INDEX IF NOT EXISTS idx_project_members_user ON core.project_members(user_id);

CREATE TABLE IF NOT EXISTS core.issue_states (
    id UUID PRIMARY KEY,
    project_id UUID NOT NULL,
    name VARCHAR(64) NOT NULL,
    category VARCHAR(32) NOT NULL,
    color VARCHAR(16),
    sort_order INT NOT NULL,
    is_default BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_issue_states_project ON core.issue_states(project_id);
