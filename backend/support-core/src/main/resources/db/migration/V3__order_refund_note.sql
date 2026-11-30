-- Orders (charges), refunds and support notes. Same rules as V2: UUID ids, integer cents,
-- text + CHECK for allowed values, and customer_id on every customer-owned row.
--
-- Tenant consistency: a child row must belong to the same customer as the row it points at.
-- Composite foreign keys on (parent_id, customer_id) make the database reject cross-tenant links,
-- e.g. a refund for customer A's order that carries customer B's customer_id.

-- Target for composite foreign keys from customer_order (V2 is already applied, so added here).
ALTER TABLE subscription ADD CONSTRAINT subscription_id_customer_id_key UNIQUE (id, customer_id);

CREATE TABLE customer_order (
    id              uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id     uuid        NOT NULL REFERENCES customer (id),
    subscription_id uuid,
    amount_cents    bigint      NOT NULL CHECK (amount_cents >= 0),
    currency        text        NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    status          text        NOT NULL CHECK (status IN ('PAID', 'FAILED', 'REFUNDED', 'PARTIALLY_REFUNDED')),
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT customer_order_id_customer_id_key UNIQUE (id, customer_id),
    -- Only checked when subscription_id is set (one-off charges have none).
    CONSTRAINT customer_order_subscription_same_customer_fkey
        FOREIGN KEY (subscription_id, customer_id) REFERENCES subscription (id, customer_id)
);

CREATE TABLE refund (
    id           uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id  uuid        NOT NULL REFERENCES customer (id),
    order_id     uuid        NOT NULL,
    amount_cents bigint      NOT NULL CHECK (amount_cents > 0),
    reason       text        NOT NULL,
    status       text        NOT NULL CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    created_at   timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT refund_order_same_customer_fkey
        FOREIGN KEY (order_id, customer_id) REFERENCES customer_order (id, customer_id)
);

CREATE TABLE note (
    id          uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id uuid        NOT NULL REFERENCES customer (id),
    ticket_id   text        NOT NULL,
    body        text        NOT NULL CHECK (btrim(body) <> ''),
    created_at  timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX customer_order_customer_id_idx ON customer_order (customer_id);
CREATE INDEX customer_order_subscription_id_idx ON customer_order (subscription_id);
CREATE INDEX refund_customer_id_idx ON refund (customer_id);
CREATE INDEX refund_order_id_idx ON refund (order_id);
CREATE INDEX note_customer_id_idx ON note (customer_id);
