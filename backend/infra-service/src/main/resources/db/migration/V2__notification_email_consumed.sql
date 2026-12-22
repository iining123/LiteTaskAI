-- V2: infra-service notifications, email logs, and idempotent-consumption tracking

-- In-app notifications produced from consumed MQ events.
CREATE TABLE IF NOT EXISTS infra.notifications (
    id UUID PRIMARY KEY,
    receiver_id UUID NOT NULL,
    type VARCHAR(64) NOT NULL,             -- ISSUE_ASSIGNED | COMMENT_MENTIONED | ISSUE_STATE_CHANGED
    title VARCHAR(255),
    content TEXT,
    target_type VARCHAR(32),               -- ISSUE | COMMENT
    target_id UUID,
    workspace_id UUID,
    project_id UUID,
    actor_id UUID,
    read BOOLEAN NOT NULL DEFAULT FALSE,
    read_at TIMESTAMP,
    event_id UUID,                         -- MQ eventId that produced this row, for traceability/dedup
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_notifications_receiver_read ON infra.notifications(receiver_id, read);
CREATE INDEX IF NOT EXISTS idx_notifications_receiver_created ON infra.notifications(receiver_id, created_at DESC);

-- Outbound email audit trail.
CREATE TABLE IF NOT EXISTS infra.email_logs (
    id UUID PRIMARY KEY,
    to_email VARCHAR(255) NOT NULL,
    subject VARCHAR(512) NOT NULL,
    body TEXT,
    type VARCHAR(64) NOT NULL,             -- PASSWORD_RESET
    status VARCHAR(32) NOT NULL,           -- SUCCESS | FAILED
    error_message TEXT,
    event_id UUID,
    sent_at TIMESTAMP,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_email_logs_to_email ON infra.email_logs(to_email, created_at DESC);

-- Idempotent consumption ledger. Composite PK so the same eventId may be
-- processed by distinct consumers (e.g. infra-notification vs infra-email).
CREATE TABLE IF NOT EXISTS infra.consumed_events (
    event_id UUID NOT NULL,
    consumer_name VARCHAR(128) NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    consumed_at TIMESTAMP NOT NULL,
    PRIMARY KEY (event_id, consumer_name)
);
