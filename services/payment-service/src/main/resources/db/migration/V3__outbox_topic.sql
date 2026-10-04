-- The outbox now publishes to a topic named per row (see messaging/schema.sql in the messaging library),
-- so a service can write to several topics. Every row written so far went to payment.events.
ALTER TABLE outbox_events ADD COLUMN topic VARCHAR(255) NOT NULL DEFAULT 'payment.events';
ALTER TABLE outbox_events ALTER COLUMN topic DROP DEFAULT;
