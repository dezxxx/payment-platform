-- the last guard: the service never lets a balance go below zero
ALTER TABLE wallets ADD CONSTRAINT ck_wallets_balance_not_negative CHECK (balance >= 0);

-- confirm claims its requestId with ON CONFLICT on this key
ALTER TABLE transactions ADD CONSTRAINT uk_transactions_user_request UNIQUE (user_uid, request_id);

-- the outcome event finds its transaction by this key, on both shards: it carries no user_uid
ALTER TABLE transactions ADD CONSTRAINT uk_transactions_payment_key UNIQUE (payment_key);

-- a deposit and a withdrawal always carry the payment key; a transfer never reaches the provider
ALTER TABLE transactions ADD CONSTRAINT ck_transactions_payment_key
    CHECK (type = 'TRANSFER' OR payment_key IS NOT NULL);

CREATE INDEX idx_wallets_user_uid ON wallets (user_uid);

CREATE INDEX idx_transactions_user_created ON transactions (user_uid, created_at);

-- support finds a transaction by the provider's id of the operation, on both shards
CREATE INDEX idx_transactions_provider_payment_id ON transactions (provider_payment_id);

-- the publisher reads only unsent events, oldest first
CREATE INDEX idx_outbox_events_unsent ON outbox_events (created_at) WHERE sent_at IS NULL;
