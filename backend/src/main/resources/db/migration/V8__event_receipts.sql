-- Event IDs survive redelivery. Old rows retain their original status, with no invented receipts.
ALTER TABLE t_outbox_event ADD COLUMN delivery_generation BIGINT NOT NULL DEFAULT 0;
ALTER TABLE t_outbox_event ADD COLUMN stream_id VARCHAR(64);
ALTER TABLE t_outbox_event ADD COLUMN published_at TIMESTAMP;
ALTER TABLE t_outbox_event ADD COLUMN next_attempt_at TIMESTAMP;
CREATE INDEX idx_outbox_retry ON t_outbox_event(status, next_attempt_at, id);

CREATE TABLE t_event_inbox (
    subscriber VARCHAR(96) NOT NULL,
    event_id BIGINT NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    first_stream_id VARCHAR(64) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    result VARCHAR(24) NOT NULL CHECK (result IN ('VERIFIED','LEGACY_UNVERIFIED')),
    processed_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(subscriber, event_id)
);

CREATE TABLE t_event_quarantine (
    stream_name VARCHAR(128) NOT NULL,
    subscriber VARCHAR(96) NOT NULL,
    record_id VARCHAR(64) NOT NULL,
    event_id BIGINT,
    reason VARCHAR(48) NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 1,
    first_seen TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_seen TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    status VARCHAR(24) NOT NULL DEFAULT 'OPEN',
    PRIMARY KEY(stream_name, subscriber, record_id)
);
CREATE INDEX idx_quarantine_open ON t_event_quarantine(status, last_seen);

-- Only the controlled maintenance role needs INSERT here. Keep runtime accounts read-only on this table.
CREATE TABLE t_event_redrive (
    event_id BIGINT NOT NULL,
    delivery_generation BIGINT NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    previous_status VARCHAR(16) NOT NULL,
    previous_stream_id VARCHAR(64),
    previous_retries INTEGER NOT NULL,
    previous_published_at TIMESTAMP,
    event_sha256 VARCHAR(64) NOT NULL,
    actor VARCHAR(128) NOT NULL,
    ticket VARCHAR(64) NOT NULL UNIQUE,
    reason VARCHAR(48) NOT NULL,
    requested_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(event_id, delivery_generation)
);
