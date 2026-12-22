-- V4: Idempotent-consumption ledger for core-service MQ consumers (export worker).
--
-- core-service consumes export.issues.requested and performs heavy work (streaming file
-- generation + S3 upload). The outbox guarantees the completion event is eventually published,
-- but without an idempotency guard a redelivered request would re-run that work and re-publish
-- a completion event. This ledger mirrors infra.consumed_events so the export worker can claim
-- (eventId, consumerName) atomically via ON CONFLICT DO NOTHING and skip duplicates.
CREATE TABLE IF NOT EXISTS core.consumed_events (
    event_id UUID NOT NULL,
    consumer_name VARCHAR(128) NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    consumed_at TIMESTAMP NOT NULL,
    PRIMARY KEY (event_id, consumer_name)
);
