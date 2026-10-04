-- Transactional outbox: events are inserted in the same transaction as the state change they
-- describe, then forwarded to Kafka by the relay.
CREATE TABLE outbox_events (
    -- Relay order. Events of one payment are written by serialized transactions, so their ids
    -- follow commit order.
    id BIGSERIAL PRIMARY KEY,
    -- Stable identity carried through Kafka; consumers deduplicate on it (delivery is at-least-once).
    event_id UUID NOT NULL,
    aggregate_id UUID NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    -- Forwarded verbatim. The relay never queries inside it, so TEXT keeps the bytes exactly as written.
    payload TEXT NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    published_at TIMESTAMP WITH TIME ZONE,
    CONSTRAINT uq_outbox_event_id UNIQUE (event_id)
);

-- The relay only reads unpublished rows; the partial index keeps that cheap as history grows.
CREATE INDEX idx_outbox_unpublished ON outbox_events (id) WHERE published_at IS NULL;
-- Used by the retention purge.
CREATE INDEX idx_outbox_published_at ON outbox_events (published_at) WHERE published_at IS NOT NULL;
CREATE INDEX idx_outbox_aggregate ON outbox_events (aggregate_id);
