CREATE TABLE provider_webhooks (
    id BIGSERIAL PRIMARY KEY,
    path VARCHAR(50) NOT NULL,
    body TEXT,
    signature VARCHAR(128),
    signature_valid BOOLEAN NOT NULL,
    payment_key UUID,
    provider_operation_id UUID,
    outcome VARCHAR(10),
    response_status INT,
    error VARCHAR(500),
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    answered_at TIMESTAMPTZ
);

CREATE INDEX idx_provider_webhooks_payment_key ON provider_webhooks (payment_key);
