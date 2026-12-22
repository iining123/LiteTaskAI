-- V2: Create Issue-related tables and local outbox events table

CREATE TABLE IF NOT EXISTS core.issue_labels (
    id UUID PRIMARY KEY,
    project_id UUID NOT NULL,
    name VARCHAR(255) NOT NULL,
    color VARCHAR(16),
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_issue_labels_uniq ON core.issue_labels(project_id, name);

CREATE TABLE IF NOT EXISTS core.issues (
    id UUID PRIMARY KEY,
    workspace_id UUID NOT NULL,
    project_id UUID NOT NULL,
    number INT NOT NULL,
    title VARCHAR(255) NOT NULL,
    description TEXT,
    state_id UUID NOT NULL,
    priority VARCHAR(32) NOT NULL DEFAULT 'MEDIUM',
    start_date DATE,
    due_date DATE,
    created_by UUID NOT NULL,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_issues_project_number ON core.issues(project_id, number);
CREATE INDEX IF NOT EXISTS idx_issues_project ON core.issues(project_id);
CREATE INDEX IF NOT EXISTS idx_issues_state ON core.issues(state_id);

CREATE TABLE IF NOT EXISTS core.issue_assignees (
    id UUID PRIMARY KEY,
    issue_id UUID NOT NULL,
    user_id UUID NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_issue_assignees_uniq ON core.issue_assignees(issue_id, user_id);

CREATE TABLE IF NOT EXISTS core.issue_label_relations (
    id UUID PRIMARY KEY,
    issue_id UUID NOT NULL,
    label_id UUID NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_issue_label_relations_uniq ON core.issue_label_relations(issue_id, label_id);

CREATE TABLE IF NOT EXISTS core.issue_activities (
    id UUID PRIMARY KEY,
    issue_id UUID NOT NULL,
    actor_id UUID NOT NULL,
    activity_type VARCHAR(64) NOT NULL,
    old_value TEXT,
    new_value TEXT,
    metadata TEXT,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_issue_activities_issue ON core.issue_activities(issue_id);

CREATE TABLE IF NOT EXISTS core.local_outbox_events (
    id UUID PRIMARY KEY,
    event_type VARCHAR(128) NOT NULL,
    exchange_name VARCHAR(128) NOT NULL,
    routing_key VARCHAR(128) NOT NULL,
    aggregate_type VARCHAR(64) NOT NULL,
    aggregate_id UUID NOT NULL,
    workspace_id UUID,
    project_id UUID,
    actor_id UUID,
    payload_json JSONB NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    retry_count INT NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMP,
    published_at TIMESTAMP,
    last_error TEXT,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_local_outbox_status_retry
    ON core.local_outbox_events(status, next_retry_at, created_at);

CREATE INDEX IF NOT EXISTS idx_local_outbox_aggregate
    ON core.local_outbox_events(aggregate_type, aggregate_id, created_at);
