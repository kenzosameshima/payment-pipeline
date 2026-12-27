-- Whose order it is: the subject of the token it was placed with. An idempotency key now belongs to its owner, so two
-- callers can use the same key without meeting each other's order.
--
-- Null for orders placed before there were owners. Nobody can say whose those are, so the service shows them to
-- operators only, and refuses a key that one of them used: replaying it would hand the order to whoever asks, and
-- placing it again could charge a customer twice.
ALTER TABLE orders ADD COLUMN owner VARCHAR(255);

ALTER TABLE orders DROP CONSTRAINT uq_orders_idempotency_key;
ALTER TABLE orders ADD CONSTRAINT uq_orders_owner_idempotency_key UNIQUE (owner, idempotency_key);
