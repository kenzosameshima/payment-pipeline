-- What operators did to orders the saga had given up on. Written in the transaction that changes the order, so there is a
-- row if and only if the change happened. Rows are only ever added.
CREATE TABLE order_interventions (
    id BIGSERIAL PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders (id),
    -- RETRY: asked again for what was unanswered. RESOLVE: closed by hand
    action VARCHAR(32) NOT NULL,
    -- The subject of the operator's token.
    operator VARCHAR(255) NOT NULL,
    note VARCHAR(500) NOT NULL,
    status_before VARCHAR(32) NOT NULL,
    status_after VARCHAR(32) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX idx_order_interventions_order ON order_interventions (order_id, id);
