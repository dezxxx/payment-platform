CREATE TABLE provider_callbacks (
    uid                 UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    provider            VARCHAR(64)  NOT NULL,
    provider_event_id   UUID         NOT NULL,
    type                VARCHAR(16)  NOT NULL,
    external_id         UUID         NOT NULL,
    transaction_uid     UUID         NOT NULL,
    status              VARCHAR(16)  NOT NULL,
    reason              VARCHAR(255),
    occurred_at         TIMESTAMPTZ  NOT NULL,
    payload             TEXT         NOT NULL,
    received_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uk_callbacks_event UNIQUE (provider, provider_event_id)
);

CREATE INDEX idx_callbacks_transaction_uid ON provider_callbacks (transaction_uid);

CREATE TABLE unknown_callbacks (
    uid         UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    provider    VARCHAR(64)  NOT NULL,
    cause       VARCHAR(32)  NOT NULL,
    payload     TEXT         NOT NULL,
    received_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE outbox_events (
    uid            UUID          PRIMARY KEY DEFAULT gen_random_uuid(),
    topic          VARCHAR(128)  NOT NULL,
    event_key      VARCHAR(64)   NOT NULL,
    payload        BYTEA         NOT NULL,
    traceparent    VARCHAR(55),
    created_at     TIMESTAMPTZ   NOT NULL DEFAULT now(),
    sent_at        TIMESTAMPTZ,
    failed_at      TIMESTAMPTZ,
    failure_reason VARCHAR(255)
);

CREATE INDEX idx_outbox_unsent ON outbox_events (created_at) WHERE sent_at IS NULL AND failed_at IS NULL;

CREATE INDEX idx_outbox_failed ON outbox_events (failed_at) WHERE failed_at IS NOT NULL;
