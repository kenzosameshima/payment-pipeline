-- Canonical schema for the tables this library reads and writes. Each service creates them in its own
-- database through its own Flyway migration (copy this DDL); the library's tests run against exactly this
-- file, so it cannot drift from the code.

-- Transactional outbox: events are inserted in the same transaction as the state change they describe,
-- then forwarded to Kafka by the relay.
CREATE TABLE IF NOT EXISTS outbox_events (
    -- Relay order. Events of one aggregate are written by serialized transactions, so their ids follow
    -- commit order.
    id BIGSERIAL PRIMARY KEY,
    -- Stable identity carried through Kafka; consumers deduplicate on it (delivery is at-least-once).
    event_id UUID NOT NULL,
    -- The Kafka message key: all messages with one key share a partition and so keep their order.
    aggregate_id UUID NOT NULL,
    -- The topic the relay publishes to.
    topic VARCHAR(255) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    -- Forwarded verbatim. The relay never queries inside it, so TEXT keeps the bytes exactly as written.
    payload TEXT NOT NULL,
    -- The trace the event was written in, as a W3C traceparent, so that publishing and handling it are part of it. Null if
    -- it was written in none.
    traceparent VARCHAR(55),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    published_at TIMESTAMP WITH TIME ZONE,
    CONSTRAINT uq_outbox_event_id UNIQUE (event_id)
);

-- The relay only reads unpublished rows; the partial index keeps that cheap as history grows.
CREATE INDEX IF NOT EXISTS idx_outbox_unpublished ON outbox_events (id) WHERE published_at IS NULL;
-- Used by the retention purge.
CREATE INDEX IF NOT EXISTS idx_outbox_published_at ON outbox_events (published_at) WHERE published_at IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_outbox_aggregate ON outbox_events (aggregate_id);

-- Every message this service has applied. A message is applied if and only if its id was inserted here, in
-- the same transaction as its effect; that is what makes redelivery harmless.
CREATE TABLE IF NOT EXISTS processed_events (
    event_id UUID PRIMARY KEY,
    processed_at TIMESTAMP WITH TIME ZONE NOT NULL
);

-- The purge deletes by age.
CREATE INDEX IF NOT EXISTS idx_processed_events_processed_at ON processed_events (processed_at);
