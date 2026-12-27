-- A settled payment can now be given back, all of it: the status REFUNDED, and an operation of the kind REFUND at the
-- provider. Neither column has a list of values to extend.
ALTER TABLE payments ADD COLUMN refunded_at TIMESTAMP WITH TIME ZONE;

-- Who asked for a refund, and why. Written in the transaction that records the operation to ask the provider for, so
-- there is a row if and only if the refund was asked for. Rows are only ever added.
CREATE TABLE payment_refund_requests (
    -- A payment is refunded in full, so it is asked for once.
    payment_id UUID PRIMARY KEY REFERENCES payments (id),
    -- The subject of the token, for a payment made over HTTP. The id of the command, for an order's payment.
    requested_by VARCHAR(255) NOT NULL,
    -- Null for a command, which carries none: whoever sent it knows why.
    reason VARCHAR(500),
    requested_at TIMESTAMP WITH TIME ZONE NOT NULL
);
