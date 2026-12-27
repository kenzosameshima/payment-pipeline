-- The order a payment was made for, set only by the order service's commands. Until now the link was the merchant
-- reference, which is free text on the HTTP API: a payment made there with an order's id as its reference passed
-- for the order's own payment, whatever its amount.
ALTER TABLE payments ADD COLUMN order_id UUID;

-- Payments made by command have the order id as their reference and no CREATE_PAYMENT idempotency record;
-- payments made over HTTP always have one.
UPDATE payments p
SET order_id = p.merchant_reference::uuid
WHERE p.merchant_reference ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
  AND NOT EXISTS (SELECT 1 FROM idempotency_records i WHERE i.payment_id = p.id AND i.operation = 'CREATE_PAYMENT');

ALTER TABLE payments ADD CONSTRAINT uq_payments_order_id UNIQUE (order_id);
