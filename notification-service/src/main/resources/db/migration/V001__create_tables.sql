CREATE TABLE notifications (
    id                  BIGSERIAL     PRIMARY KEY,
    event_id            UUID          NOT NULL,
    user_uid            UUID          NOT NULL,
    subject             VARCHAR(255)  NOT NULL,
    message             TEXT          NOT NULL,
    notification_status VARCHAR(16)   NOT NULL DEFAULT 'NEW',
    created_by          VARCHAR(64)   NOT NULL,
    created_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),
    modified_at         TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT uk_notifications_event UNIQUE (event_id),
    CONSTRAINT ck_notifications_status CHECK (notification_status IN ('NEW', 'COMPLETED'))
);

CREATE INDEX idx_notifications_user ON notifications (user_uid, created_at DESC, id DESC);

CREATE TABLE email_outbox (
    notification_id BIGINT         PRIMARY KEY REFERENCES notifications (id),
    recipient       VARCHAR(1024)  NOT NULL,
    next_attempt_at TIMESTAMPTZ    NOT NULL DEFAULT now(),
    sent_at         TIMESTAMPTZ,
    failed_at       TIMESTAMPTZ,
    failure_reason  VARCHAR(255)
);

CREATE INDEX idx_email_outbox_due ON email_outbox (next_attempt_at) WHERE sent_at IS NULL AND failed_at IS NULL;

CREATE INDEX idx_email_outbox_failed ON email_outbox (failed_at) WHERE failed_at IS NOT NULL;
