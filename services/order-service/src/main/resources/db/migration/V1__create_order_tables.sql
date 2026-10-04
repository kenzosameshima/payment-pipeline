-- An order is also the state of its saga: the status says which step it is waiting for, and the deadline says
-- when that wait counts as stuck.
CREATE TABLE orders (
    id UUID PRIMARY KEY,
    -- The client's Idempotency-Key. One order per key; the fingerprint detects the key being reused for a
    -- different request.
    idempotency_key VARCHAR(128) NOT NULL,
    request_fingerprint VARCHAR(64) NOT NULL,
    amount NUMERIC(19, 4) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    -- AWAITING_PAYMENT, AWAITING_STOCK, AWAITING_SETTLEMENT: the step the saga is waiting for
    -- CANCELLING: undoing earlier steps; the *_pending flags say which are not yet confirmed
    -- CONFIRMED, CANCELLED, REJECTED: finished
    -- NEEDS_ATTENTION: automation has given up and a person must look (see failure_reason)
    status VARCHAR(32) NOT NULL,
    failure_reason VARCHAR(500),
    payment_id UUID,
    -- When the current wait counts as stuck; null once the order is finished.
    deadline_at TIMESTAMP WITH TIME ZONE,
    -- Retries of the current step (settlement, or the compensations).
    attempts INTEGER NOT NULL DEFAULT 0,
    void_payment_pending BOOLEAN NOT NULL DEFAULT FALSE,
    release_stock_pending BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_orders_idempotency_key UNIQUE (idempotency_key)
);

-- The timeout scan reads only orders that have a deadline.
CREATE INDEX idx_orders_deadline ON orders (deadline_at) WHERE deadline_at IS NOT NULL;
CREATE INDEX idx_orders_status ON orders (status);

CREATE TABLE order_items (
    order_id UUID NOT NULL REFERENCES orders (id),
    sku VARCHAR(64) NOT NULL,
    quantity INTEGER NOT NULL CHECK (quantity > 0),
    PRIMARY KEY (order_id, sku)
);
