ALTER TABLE transactions ADD COLUMN external_id UUID;

-- support finds a transaction by the provider's id of the operation, on both shards
CREATE INDEX idx_transactions_external_id ON transactions (external_id);

-- the country of the payer, a deposit only: without it the creation of the payment cannot be repeated
ALTER TABLE transactions ADD COLUMN country VARCHAR(3);

-- the recovery of a payment: when a PENDING transaction is taken next and how many times it was taken.
-- The default starts it a minute after the confirm, the payment is created within seconds
ALTER TABLE transactions ADD COLUMN next_check_at TIMESTAMPTZ NOT NULL DEFAULT now() + INTERVAL '1 minute';
ALTER TABLE transactions ADD COLUMN check_attempts INTEGER NOT NULL DEFAULT 0;

CREATE INDEX idx_transactions_pending ON transactions (next_check_at) WHERE status = 'PENDING';

-- a payment is known by the uid of its transaction. An unfinished one is still known by its payment_key: without the
-- column its outcome would never find the transaction, so the migration stops until the old version finishes them
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM transactions WHERE status = 'PENDING' AND type <> 'TRANSFER') THEN
        RAISE EXCEPTION 'PENDING deposits or withdrawals exist, finish them before the upgrade';
    END IF;
END $$;

ALTER TABLE transactions DROP COLUMN payment_key;

CREATE TABLE outbox_events (
    uid UUID PRIMARY KEY,
    created_at TIMESTAMP NOT NULL DEFAULT now(),
    transaction_uid UUID NOT NULL REFERENCES transactions (uid),
    user_uid UUID NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    payload JSONB NOT NULL,
    traceparent VARCHAR(55),
    sent_at TIMESTAMP,
    failed_at TIMESTAMP,
    failure_reason VARCHAR(255)
);

-- the publisher reads only unsent events, oldest first
CREATE INDEX idx_outbox_events_unsent ON outbox_events (created_at) WHERE sent_at IS NULL AND failed_at IS NULL;

CREATE INDEX idx_outbox_events_failed ON outbox_events (failed_at) WHERE failed_at IS NOT NULL;
