-- What an idempotency key was first used for. A retry carries the same fingerprint and replays the stored
-- result; the same key with a different request is refused instead of answered with the first request's result.
-- Null for keys recorded before this column existed: those keep replaying without the check.
ALTER TABLE idempotency_records ADD COLUMN request_fingerprint VARCHAR(64);
