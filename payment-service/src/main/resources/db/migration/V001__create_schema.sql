CREATE TABLE payment_methods (
    uid             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    code            VARCHAR(32) NOT NULL,
    name            VARCHAR(64) NOT NULL,
    provider_method VARCHAR(32) NOT NULL,
    active          BOOLEAN     NOT NULL DEFAULT TRUE,
    CONSTRAINT uk_payment_methods_code UNIQUE (code)
);

CREATE TABLE payment_method_rules (
    uid                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    payment_method_uid UUID          NOT NULL,
    currency_code      CHAR(3)       NOT NULL,
    country_alpha3     CHAR(3),
    min_amount         NUMERIC(19,4) NOT NULL,
    max_amount         NUMERIC(19,4) NOT NULL,
    CONSTRAINT fk_rules_method FOREIGN KEY (payment_method_uid) REFERENCES payment_methods (uid),
    CONSTRAINT ck_rules_amounts CHECK (min_amount > 0 AND max_amount >= min_amount),
    -- one rule without a country per method and currency, so the rule choice is never ambiguous
    CONSTRAINT uk_rules_method_currency_country
        UNIQUE NULLS NOT DISTINCT (payment_method_uid, currency_code, country_alpha3)
);

CREATE TABLE payments (
    payment_id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    payment_key         UUID          NOT NULL,
    user_uid            UUID          NOT NULL,
    type                VARCHAR(16)   NOT NULL,
    status              VARCHAR(16)   NOT NULL,
    amount              NUMERIC(19,2) NOT NULL,
    currency_code       CHAR(3)       NOT NULL,
    payment_method_uid  UUID,
    provider_payment_id UUID,
    failure_reason      VARCHAR(64),
    next_check_at       TIMESTAMPTZ   NOT NULL,
    check_attempts      INTEGER       NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT uk_payments_payment_key UNIQUE (payment_key),
    CONSTRAINT fk_payments_method FOREIGN KEY (payment_method_uid) REFERENCES payment_methods (uid),
    CONSTRAINT ck_payments_amount CHECK (amount > 0),
    CONSTRAINT ck_payments_type CHECK (type IN ('DEPOSIT', 'WITHDRAWAL')),
    CONSTRAINT ck_payments_status CHECK (status IN ('NEW', 'PENDING', 'SUCCESS', 'FAILED')),
    CONSTRAINT ck_payments_check_attempts CHECK (check_attempts >= 0)
);

-- the reconciliation and payment.new.stale read only the rows whose outcome is still unknown
CREATE INDEX idx_payments_new ON payments (next_check_at) WHERE status = 'NEW';
