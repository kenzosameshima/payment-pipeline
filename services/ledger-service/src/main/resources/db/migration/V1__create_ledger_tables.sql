-- Every event this service has applied. An event is applied if and only if its id was inserted
-- here, in the same transaction as its effect; that is what makes redelivery harmless.
CREATE TABLE processed_events (
    event_id UUID PRIMARY KEY,
    processed_at TIMESTAMP WITH TIME ZONE NOT NULL
);

-- The purge deletes by age.
CREATE INDEX idx_processed_events_processed_at ON processed_events (processed_at);

-- One row per settled payment. The unique payment_id is a second line of defence: a payment can be
-- settled once, even if a buggy producer emitted two settlement events with different event ids.
CREATE TABLE ledger_entries (
    id BIGSERIAL PRIMARY KEY,
    payment_id UUID NOT NULL,
    event_id UUID NOT NULL,
    merchant_reference VARCHAR(128) NOT NULL,
    amount NUMERIC(19, 4) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    settled_at TIMESTAMP WITH TIME ZONE NOT NULL,
    recorded_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_ledger_entries_payment UNIQUE (payment_id)
);

-- Running total per currency. Updated with an atomic increment, never read-modify-write.
CREATE TABLE balances (
    currency VARCHAR(3) PRIMARY KEY,
    total NUMERIC(19, 4) NOT NULL,
    entries BIGINT NOT NULL
);
