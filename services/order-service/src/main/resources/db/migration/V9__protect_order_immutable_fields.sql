-- What was ordered, and what it costs, is settled when the order is placed. The saga changes everything else.
CREATE FUNCTION protect_order_fields() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'The amount, currency, idempotency key and fingerprint of order % cannot be changed', OLD.id;
END
$$;

-- Not named refuse_..._change: that name would take away the service's right to update orders at all (see
-- database/afterMigrate.sql).
CREATE TRIGGER orders_fields_immutable BEFORE UPDATE ON orders
    FOR EACH ROW
    WHEN ((OLD.amount, OLD.currency, OLD.idempotency_key, OLD.request_fingerprint)
          IS DISTINCT FROM (NEW.amount, NEW.currency, NEW.idempotency_key, NEW.request_fingerprint))
    EXECUTE FUNCTION protect_order_fields();

CREATE TRIGGER order_items_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON order_items
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_record_change();
