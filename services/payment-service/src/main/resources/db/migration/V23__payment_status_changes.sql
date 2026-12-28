-- Every status a payment has had, when, and what changed it. The database writes this itself, so there is no way to change a status
-- without a trace of it. The history starts with this migration: the first row of an older payment is its next change.
CREATE TABLE payment_status_changes (
    id BIGSERIAL PRIMARY KEY,
    payment_id UUID NOT NULL REFERENCES payments (id),
    -- Null for the row the payment was created with.
    status_before VARCHAR(32),
    status_after VARCHAR(32) NOT NULL,
    -- HTTP, the type of a command, or PROVIDER_ANSWER. DATABASE: changed by hand, not by the service.
    cause VARCHAR(64) NOT NULL,
    -- The id of the message or provider operation, if there was one.
    cause_id VARCHAR(64),
    -- The subject of the token of whoever asked for it; for DATABASE, the database user. Null if nobody did in person.
    actor VARCHAR(255),
    reason VARCHAR(500),
    changed_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX idx_payment_status_changes_payment ON payment_status_changes (payment_id, id);

-- Who asked for it over HTTP, so that the provider's answer, which comes later, can be put down to them. Null for a command.
ALTER TABLE provider_operations ADD COLUMN requested_by VARCHAR(255);

-- The service says why it is about to change something with settings that last until its transaction ends (see ChangeCause).
-- Without them somebody used the database directly. It runs with the rights of its owner, so that the service needs none to write
-- here and cannot add a row that is not true.
CREATE FUNCTION record_payment_status_change() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
DECLARE
    known_cause TEXT := NULLIF(current_setting('audit.cause', TRUE), '');
BEGIN
    INSERT INTO payment_status_changes (payment_id, status_before, status_after, cause, cause_id, actor, reason, changed_at)
    VALUES (NEW.id,
            CASE TG_OP WHEN 'UPDATE' THEN OLD.status END,
            NEW.status,
            COALESCE(known_cause, 'DATABASE'),
            NULLIF(current_setting('audit.cause_id', TRUE), ''),
            CASE WHEN known_cause IS NULL THEN session_user ELSE NULLIF(current_setting('audit.actor', TRUE), '') END,
            NEW.decline_reason,
            now());
    RETURN NULL;
END
$$;

CREATE TRIGGER payments_status_created AFTER INSERT ON payments
    FOR EACH ROW EXECUTE FUNCTION record_payment_status_change();
CREATE TRIGGER payments_status_changed AFTER UPDATE ON payments
    FOR EACH ROW WHEN (OLD.status IS DISTINCT FROM NEW.status) EXECUTE FUNCTION record_payment_status_change();

-- What is written stays.
CREATE FUNCTION refuse_record_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'This table is only ever added to: % on % refused', TG_OP, TG_TABLE_NAME;
END
$$;

CREATE TRIGGER payment_status_changes_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON payment_status_changes
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_record_change();
CREATE TRIGGER payment_refund_requests_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON payment_refund_requests
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_record_change();
