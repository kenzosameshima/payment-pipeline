-- Stock per SKU. The CHECK constraints are the last line of defence against overselling: whatever the
-- application does, the database refuses a negative level.
CREATE TABLE stock (
    sku VARCHAR(64) PRIMARY KEY,
    available INTEGER NOT NULL CHECK (available >= 0),
    reserved INTEGER NOT NULL DEFAULT 0 CHECK (reserved >= 0),
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
);

-- One row per order that asked for stock, whatever the outcome. The primary key makes "one reservation per
-- order" a fact of the schema, and the row doubles as a tombstone: once an order's reservation is RELEASED, a
-- late ReserveStock for it finds the row and does nothing.
--   RESERVED  the stock is held for the order
--   REJECTED  there was not enough stock; nothing was held
--   RELEASED  the hold was given back (or the order was cancelled before it held anything)
CREATE TABLE reservations (
    order_id UUID PRIMARY KEY,
    status VARCHAR(16) NOT NULL,
    reason VARCHAR(500),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE reservation_items (
    order_id UUID NOT NULL REFERENCES reservations (order_id),
    sku VARCHAR(64) NOT NULL,
    quantity INTEGER NOT NULL CHECK (quantity > 0),
    PRIMARY KEY (order_id, sku)
);
