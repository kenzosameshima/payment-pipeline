-- What a unit costs, in each currency it is sold in. A new price is a new row and the latest row counts, so rows are only ever
-- added, and it stays known who set which price and when. An item without a price cannot be ordered.
CREATE TABLE prices (
    id BIGSERIAL PRIMARY KEY,
    sku VARCHAR(64) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    unit_price NUMERIC(19, 4) NOT NULL CHECK (unit_price > 0),
    -- The subject of the token it was set with.
    set_by VARCHAR(255) NOT NULL,
    set_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX idx_prices_latest ON prices (sku, currency, id DESC);

-- What was charged for a unit. Null for the orders that are already here: their amount came from the customer.
ALTER TABLE order_items ADD COLUMN unit_price NUMERIC(19, 4);
