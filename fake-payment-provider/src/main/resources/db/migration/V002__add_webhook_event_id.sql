-- the default is computed for every stored row, so each one gets its own id
ALTER TABLE webhooks ADD COLUMN event_id UUID NOT NULL DEFAULT uuidv7() UNIQUE;
