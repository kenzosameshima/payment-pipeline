-- What the saga knows about the customer's money, so that no order is closed while they may still be charged.
--
-- False for the orders that are already here. That means "not known", which is the safe side: if its void is not
-- confirmed, such an order cannot be refunded or closed until the payment service was asked again and has said how the
-- payment stands.

-- The payment service has said that the money was taken. It stays true after a refund, which is no longer pending then.
ALTER TABLE orders ADD COLUMN payment_taken BOOLEAN NOT NULL DEFAULT FALSE;

-- RefundPayment was sent and not confirmed, like void_payment_pending and release_stock_pending.
ALTER TABLE orders ADD COLUMN refund_payment_pending BOOLEAN NOT NULL DEFAULT FALSE;

-- The pending void or refund was answered, but the payment is not undone: a person has to settle it outside the system.
-- False if there was no answer, because then asking again is what helps.
ALTER TABLE orders ADD COLUMN payment_undo_failed BOOLEAN NOT NULL DEFAULT FALSE;

-- A payment is voided or refunded, never both.
ALTER TABLE orders ADD CONSTRAINT ck_orders_one_payment_undo CHECK (NOT (void_payment_pending AND refund_payment_pending));
