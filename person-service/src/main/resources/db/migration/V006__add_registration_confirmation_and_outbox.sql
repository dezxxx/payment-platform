ALTER TABLE person.individuals ADD COLUMN registration_completed_at TIMESTAMP;

UPDATE person.individuals SET registration_completed_at = created;

CREATE INDEX idx_individuals_unconfirmed ON person.individuals (created)
    WHERE registration_completed_at IS NULL;

CREATE TABLE person.outbox_events (
    uid UUID PRIMARY KEY,
    created_at TIMESTAMP NOT NULL,
    user_uid UUID NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    payload JSONB NOT NULL,
    traceparent VARCHAR(55),
    sent_at TIMESTAMP,
    failed_at TIMESTAMP,
    failure_reason VARCHAR(255)
);

CREATE INDEX idx_outbox_events_unsent ON person.outbox_events (created_at)
    WHERE sent_at IS NULL AND failed_at IS NULL;

CREATE INDEX idx_outbox_events_failed ON person.outbox_events (failed_at)
    WHERE failed_at IS NOT NULL;
