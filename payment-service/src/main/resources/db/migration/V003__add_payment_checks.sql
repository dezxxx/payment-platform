-- the payment is known everywhere by the id of its transaction; the stored rows keep the id the provider knows them by
ALTER TABLE payments RENAME COLUMN payment_key TO transaction_uid;
ALTER TABLE payments RENAME CONSTRAINT uk_payments_payment_key TO uk_payments_transaction_uid;

-- the id the provider created, under the name it has everywhere
ALTER TABLE payments RENAME COLUMN provider_payment_id TO external_id;

-- the default only fills the stored rows: those without a final status are checked at once; a new row always brings
-- its own time
ALTER TABLE payments ADD COLUMN next_check_at TIMESTAMPTZ NOT NULL DEFAULT now();
ALTER TABLE payments ALTER COLUMN next_check_at DROP DEFAULT;

ALTER TABLE payments ADD COLUMN check_attempts INTEGER NOT NULL DEFAULT 0;
ALTER TABLE payments ADD CONSTRAINT ck_payments_check_attempts CHECK (check_attempts >= 0);

-- the reconciliation reads only the rows without a final status
DROP INDEX idx_payments_new;
CREATE INDEX idx_payments_unfinished ON payments (next_check_at) WHERE status IN ('NEW', 'PENDING');
