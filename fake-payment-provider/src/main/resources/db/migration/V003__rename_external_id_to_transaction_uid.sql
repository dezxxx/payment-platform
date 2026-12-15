-- the merchant's id of the operation is the id of its transaction; the provider's own id stays uid
ALTER TABLE transactions RENAME COLUMN external_id TO transaction_uid;
ALTER TABLE transactions RENAME CONSTRAINT uk_transactions_merchant_external_id TO uk_transactions_merchant_transaction_uid;

ALTER TABLE payouts RENAME COLUMN external_id TO transaction_uid;
ALTER TABLE payouts RENAME CONSTRAINT uk_payouts_merchant_external_id TO uk_payouts_merchant_transaction_uid;

-- a notification not delivered yet goes out in the new form, the only one the merchant understands: the new names and
-- the fields the old body did not have
UPDATE webhooks
SET payload = (payload - 'id' - 'externalId' - 'metadata')
    || jsonb_build_object('uid', payload -> 'id', 'transactionUid', payload -> 'externalId', 'eventId', event_id,
                          'type', CASE event_type WHEN 'TRANSACTION' THEN 'PAYMENT' ELSE event_type END,
                          'occurredAt', created_at)
WHERE direction = 'OUTBOUND' AND NOT delivered AND payload ? 'id';
