-- What a payment is for, and how much it is, is settled when it is made. Only how it stands changes.
CREATE FUNCTION protect_payment_fields() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'The amount, currency, order and merchant reference of payment % cannot be changed', OLD.id;
END
$$;

-- Not named refuse_..._change: that name would take away the service's right to update payments at all (see
-- database/afterMigrate.sql). The service writes some of these columns again with every update, unchanged, which is allowed.
CREATE TRIGGER payments_fields_immutable BEFORE UPDATE ON payments
    FOR EACH ROW
    WHEN ((OLD.amount, OLD.currency, OLD.order_id, OLD.merchant_reference)
          IS DISTINCT FROM (NEW.amount, NEW.currency, NEW.order_id, NEW.merchant_reference))
    EXECUTE FUNCTION protect_payment_fields();
