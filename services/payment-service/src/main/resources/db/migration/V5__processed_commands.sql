-- Commands arrive from the order service, and each is applied exactly once: the id of every command this
-- service has applied is recorded here, in the transaction of its effect (see messaging/schema.sql in the
-- messaging library).
CREATE TABLE processed_events (
    event_id UUID PRIMARY KEY,
    processed_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX idx_processed_events_processed_at ON processed_events (processed_at);
