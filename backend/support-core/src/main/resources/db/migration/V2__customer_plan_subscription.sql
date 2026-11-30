-- Customers, plans and subscriptions.
-- IDs are UUIDs (not guessable); money is integer minor units; allowed values are CHECK constraints.
-- In Phase A the customer is the tenant: every customer-owned row carries customer_id.

CREATE TABLE customer (
    id         uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    email      text        NOT NULL UNIQUE,
    name       text        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE plan (
    id               uuid   PRIMARY KEY DEFAULT gen_random_uuid(),
    code             text   NOT NULL UNIQUE,
    name             text   NOT NULL,
    price_cents      bigint NOT NULL CHECK (price_cents >= 0),
    currency         text   NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    billing_interval text   NOT NULL CHECK (billing_interval IN ('MONTH', 'YEAR'))
);

CREATE TABLE subscription (
    id                 uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id        uuid        NOT NULL REFERENCES customer (id),
    plan_id            uuid        NOT NULL REFERENCES plan (id),
    status             text        NOT NULL CHECK (status IN ('TRIALING', 'ACTIVE', 'PAST_DUE', 'CANCELED')),
    current_period_end timestamptz NOT NULL,
    created_at         timestamptz NOT NULL DEFAULT now()
);

-- Every tenant-scoped read filters by customer_id.
CREATE INDEX subscription_customer_id_idx ON subscription (customer_id);
CREATE INDEX subscription_plan_id_idx ON subscription (plan_id);
