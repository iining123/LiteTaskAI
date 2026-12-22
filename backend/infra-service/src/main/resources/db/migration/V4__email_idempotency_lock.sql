-- V4: email sending lock
-- Replace uniq_email_logs_success with a broader index that prevents concurrent SENDING inserts
-- as well as duplicate SUCCESS inserts.

DROP INDEX IF EXISTS infra.uniq_email_logs_success;

CREATE UNIQUE INDEX IF NOT EXISTS uniq_email_logs_idempotency
    ON infra.email_logs (event_id) WHERE status IN ('SUCCESS', 'SENDING');
