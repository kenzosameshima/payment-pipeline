-- The trace each event was written in, as a W3C traceparent, so that publishing and handling it are part of it (see
-- messaging/schema.sql). Null for the events that are already here.
ALTER TABLE outbox_events ADD COLUMN traceparent VARCHAR(55);
