-- Every status an order has had, when, and what changed it. The database writes this itself, so there is no way to change a status
-- without a trace of it. The history starts with this migration: the first row of an older order is its next change.
CREATE TABLE order_status_changes (
    id BIGSERIAL PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders (id),
    -- Null for the row the order was created with.
    status_before VARCHAR(32),
    status_after VARCHAR(32) NOT NULL,
    -- PLACED, the type of an event, TIMEOUT, or what an operator did: RETRY, RESOLVE, REFUND. DATABASE: changed by hand, not by the
    -- service.
    cause VARCHAR(64) NOT NULL,
    -- The id of the message or provider operation, if there was one.
    cause_id VARCHAR(64),
    -- The subject of the token of whoever asked for it; for DATABASE, the database user. Null if nobody did in person.
    actor VARCHAR(255),
    reason VARCHAR(500),
    changed_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX idx_order_status_changes_order ON order_status_changes (order_id, id);

-- The service says why it is about to change something with settings that last until its transaction ends (see ChangeCause).
-- Without them somebody used the database directly. It runs with the rights of its owner, so that the service needs none to write
-- here and cannot add a row that is not true.
CREATE FUNCTION record_order_status_change() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
DECLARE
    known_cause TEXT := NULLIF(current_setting('audit.cause', TRUE), '');
BEGIN
    INSERT INTO order_status_changes (order_id, status_before, status_after, cause, cause_id, actor, reason, changed_at)
    VALUES (NEW.id,
            CASE TG_OP WHEN 'UPDATE' THEN OLD.status END,
            NEW.status,
            COALESCE(known_cause, 'DATABASE'),
            NULLIF(current_setting('audit.cause_id', TRUE), ''),
            CASE WHEN known_cause IS NULL THEN session_user ELSE NULLIF(current_setting('audit.actor', TRUE), '') END,
            NEW.failure_reason,
            now());
    RETURN NULL;
END
$$;

CREATE TRIGGER orders_status_created AFTER INSERT ON orders
    FOR EACH ROW EXECUTE FUNCTION record_order_status_change();
CREATE TRIGGER orders_status_changed AFTER UPDATE ON orders
    FOR EACH ROW WHEN (OLD.status IS DISTINCT FROM NEW.status) EXECUTE FUNCTION record_order_status_change();

-- What is written stays.
CREATE FUNCTION refuse_record_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'This table is only ever added to: % on % refused', TG_OP, TG_TABLE_NAME;
END
$$;

CREATE TRIGGER order_status_changes_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON order_status_changes
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_record_change();
CREATE TRIGGER order_interventions_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON order_interventions
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_record_change();
CREATE TRIGGER prices_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON prices
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_record_change();
