CREATE TABLE merchants (
    id BIGSERIAL PRIMARY KEY,
    login VARCHAR(50) NOT NULL,
    secret_key_hash VARCHAR(255) NOT NULL,
    webhook_secret_encrypted BYTEA NOT NULL,
    name VARCHAR(100) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uk_merchants_login UNIQUE (login)
);

CREATE TABLE transactions (
    id BIGSERIAL PRIMARY KEY,
    uid UUID NOT NULL DEFAULT uuidv7(),
    merchant_id BIGINT NOT NULL REFERENCES merchants (id),
    external_id VARCHAR(100) NOT NULL,
    amount NUMERIC(18, 2) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    method VARCHAR(50) NOT NULL,
    status VARCHAR(20) NOT NULL,
    description VARCHAR(255),
    notification_url VARCHAR(2048) NOT NULL,
    metadata JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ,
    CONSTRAINT uk_transactions_uid UNIQUE (uid),
    CONSTRAINT uk_transactions_merchant_external_id UNIQUE (merchant_id, external_id),
    CONSTRAINT ck_transactions_amount CHECK (amount > 0),
    CONSTRAINT ck_transactions_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT ck_transactions_method CHECK (method IN ('CARD', 'BANK_TRANSFER')),
    CONSTRAINT ck_transactions_status CHECK (status IN ('PENDING', 'SUCCESS', 'FAILED'))
);

CREATE INDEX idx_transactions_merchant_date ON transactions (merchant_id, created_at);
CREATE INDEX idx_transactions_pending ON transactions (created_at) WHERE status = 'PENDING';

CREATE TABLE payouts (
    id BIGSERIAL PRIMARY KEY,
    uid UUID NOT NULL DEFAULT uuidv7(),
    merchant_id BIGINT NOT NULL REFERENCES merchants (id),
    external_id VARCHAR(100) NOT NULL,
    amount NUMERIC(18, 2) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    status VARCHAR(20) NOT NULL,
    notification_url VARCHAR(2048) NOT NULL,
    metadata JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ,
    CONSTRAINT uk_payouts_uid UNIQUE (uid),
    CONSTRAINT uk_payouts_merchant_external_id UNIQUE (merchant_id, external_id),
    CONSTRAINT ck_payouts_amount CHECK (amount > 0),
    CONSTRAINT ck_payouts_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT ck_payouts_status CHECK (status IN ('PENDING', 'SUCCESS', 'FAILED'))
);

CREATE INDEX idx_payouts_merchant_date ON payouts (merchant_id, created_at);
CREATE INDEX idx_payouts_pending ON payouts (created_at) WHERE status = 'PENDING';

CREATE TABLE webhooks (
    id BIGSERIAL PRIMARY KEY,
    event_id UUID NOT NULL DEFAULT uuidv7() UNIQUE,
    merchant_id BIGINT NOT NULL REFERENCES merchants (id),
    direction VARCHAR(10) NOT NULL,
    event_type VARCHAR(50) NOT NULL,
    entity_id BIGINT NOT NULL,
    payload JSONB NOT NULL,
    notification_url VARCHAR(2048),
    delivered BOOLEAN NOT NULL DEFAULT FALSE,
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ,
    last_error VARCHAR(500),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    delivered_at TIMESTAMPTZ,
    CONSTRAINT ck_webhooks_direction CHECK (direction IN ('INBOUND', 'OUTBOUND')),
    CONSTRAINT ck_webhooks_event_type CHECK (event_type IN ('TRANSACTION', 'PAYOUT')),
    CONSTRAINT ck_webhooks_attempts CHECK (attempts >= 0),
    CONSTRAINT ck_webhooks_outbound_target CHECK (direction = 'INBOUND' OR (notification_url IS NOT NULL AND next_attempt_at IS NOT NULL))
);

-- the delivery scheduler reads only undelivered outbound rows that are due
CREATE INDEX idx_webhooks_due ON webhooks (next_attempt_at) WHERE direction = 'OUTBOUND' AND NOT delivered;
