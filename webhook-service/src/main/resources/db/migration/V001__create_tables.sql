CREATE TABLE provider_calls (
    transaction_id UUID PRIMARY KEY,
    operation VARCHAR(10) NOT NULL,
    request JSONB NOT NULL,
    status VARCHAR(20) NOT NULL,
    provider_may_have_created BOOLEAN NOT NULL DEFAULT false,
    provider_operation_id UUID,
    attempts INT NOT NULL DEFAULT 0,
    last_error VARCHAR(500),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_provider_calls_operation CHECK (operation IN ('DEPOSIT', 'WITHDRAWAL')),
    CONSTRAINT ck_provider_calls_status CHECK (status IN ('CALLING', 'UNKNOWN', 'NOT_REACHED', 'ACCEPTED',
                                                          'REFUSED', 'FAILED_UNAVAILABLE', 'DEAD_LETTERED')),
    CONSTRAINT ck_provider_calls_attempts CHECK (attempts >= 0)
);

CREATE TABLE provider_webhooks (
    id BIGSERIAL PRIMARY KEY,
    path VARCHAR(50) NOT NULL,
    body TEXT,
    signature VARCHAR(128),
    signature_valid BOOLEAN NOT NULL,
    transaction_id UUID,
    provider_operation_id UUID,
    outcome VARCHAR(10),
    response_status INT,
    error VARCHAR(500),
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    answered_at TIMESTAMPTZ
);

CREATE INDEX idx_provider_webhooks_transaction ON provider_webhooks (transaction_id);
