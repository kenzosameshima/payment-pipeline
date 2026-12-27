-- Orders whose payment was voided before there was one. The row makes an authorization that turns up later (a dead
-- letter that is reprocessed, say) do nothing: the order has been given up.
CREATE TABLE voided_orders (
    order_id UUID PRIMARY KEY,
    voided_at TIMESTAMP WITH TIME ZONE NOT NULL
);
