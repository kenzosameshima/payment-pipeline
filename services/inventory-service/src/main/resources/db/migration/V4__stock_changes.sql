-- Who set the free quantity of a SKU, from what to what, and when. Written in the transaction that sets it, so there is a row if and
-- only if it was set. Orders move the free quantity too; what they did is in reservations, not here. The history starts with this
-- migration.
CREATE TABLE stock_changes (
    id BIGSERIAL PRIMARY KEY,
    sku VARCHAR(64) NOT NULL,
    -- Null if the change created the SKU.
    available_before INTEGER,
    available_after INTEGER NOT NULL,
    -- The subject of the token it was set with.
    changed_by VARCHAR(255) NOT NULL,
    changed_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX idx_stock_changes_sku ON stock_changes (sku, id);

-- What is written stays. The name of the function also keeps the service from having the right to try (see database/afterMigrate.sql).
CREATE FUNCTION refuse_record_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'This table is only ever added to: % on % refused', TG_OP, TG_TABLE_NAME;
END
$$;

CREATE TRIGGER stock_changes_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON stock_changes
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_record_change();
