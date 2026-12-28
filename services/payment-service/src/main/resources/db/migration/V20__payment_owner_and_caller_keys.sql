-- Whose payment it is: the subject of the token it was created with. Only that caller, or an operator, may act on it.
-- Null for a payment made for an order, which its order's commands move, and for payments made before there were
-- owners: nobody can say whose those are, so they are left to operators.
ALTER TABLE payments ADD COLUMN owner VARCHAR(255);

-- An idempotency key belongs to the caller that sent it, so two callers can use the same key without meeting each
-- other's result. Null for keys recorded before that. The service refuses those: replaying one would show its payment
-- to whoever asks, and running the request again could be a second payment for a late retry.
ALTER TABLE idempotency_records ADD COLUMN caller VARCHAR(255);

ALTER TABLE idempotency_records DROP CONSTRAINT uq_idempotency_operation_key;
ALTER TABLE idempotency_records ADD CONSTRAINT uq_idempotency_caller_operation_key UNIQUE (caller, operation, idempotency_key);
