-- What this service has asked, or is about to ask, the payment provider. The row commits before the call is made and
-- its id is the idempotency key of every attempt, so a call whose answer was lost can be made again safely.
CREATE TABLE provider_operations (
    id UUID PRIMARY KEY,
    -- The order they were asked for. Those of one payment are carried out one at a time, in this order.
    seq BIGINT GENERATED ALWAYS AS IDENTITY,
    payment_id UUID NOT NULL REFERENCES payments (id),
    kind VARCHAR(16) NOT NULL,
    status VARCHAR(16) NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL,
    provider_reference VARCHAR(128),
    reason VARCHAR(255),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_provider_operations_payment_kind UNIQUE (payment_id, kind)
);

CREATE INDEX idx_provider_operations_pending ON provider_operations (next_attempt_at) WHERE status = 'PENDING';
