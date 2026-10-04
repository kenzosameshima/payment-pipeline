-- Payments can now be declined or voided, not only authorized and settled.
ALTER TABLE payments ADD COLUMN voided_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE payments ADD COLUMN decline_reason VARCHAR(255);
