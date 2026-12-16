-- One row per carried-out plan change. An upgrade is APPLIED at once (the subscription's plan
-- changes and a prorated PAID order may be charged); a downgrade or same-price change is SCHEDULED
-- for the end of the current period and the subscription's plan stays as it is. approval_id is
-- nullable for the later no-approval path; ticket_id is always set. Everything stays within one
-- customer through composite foreign keys.
CREATE TABLE plan_change (
    id              uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id     uuid        NOT NULL REFERENCES customer (id),
    subscription_id uuid        NOT NULL,
    from_plan_id    uuid        NOT NULL REFERENCES plan (id),
    to_plan_id      uuid        NOT NULL REFERENCES plan (id),
    direction       text        NOT NULL CHECK (direction IN ('UPGRADE', 'DOWNGRADE', 'SAME_PRICE')),
    status          text        NOT NULL CHECK (status IN ('APPLIED', 'SCHEDULED')),
    effective_at    timestamptz NOT NULL,
    proration_cents bigint      NOT NULL CHECK (proration_cents >= 0),
    order_id        uuid,
    ticket_id       text        NOT NULL,
    approval_id     uuid,
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT plan_change_one_per_approval UNIQUE (approval_id),
    CONSTRAINT plan_change_subscription_same_customer_fkey
        FOREIGN KEY (subscription_id, customer_id) REFERENCES subscription (id, customer_id),
    CONSTRAINT plan_change_order_same_customer_fkey
        FOREIGN KEY (order_id, customer_id) REFERENCES customer_order (id, customer_id),
    CONSTRAINT plan_change_ticket_same_customer_fkey
        FOREIGN KEY (ticket_id, customer_id) REFERENCES ticket (id, customer_id),
    CONSTRAINT plan_change_approval_same_customer_fkey
        FOREIGN KEY (approval_id, customer_id) REFERENCES approval (id, customer_id),
    CONSTRAINT plan_change_to_another_plan CHECK (from_plan_id <> to_plan_id),
    -- Only an upgrade is applied at once, and only an applied upgrade can carry a charge.
    CONSTRAINT plan_change_upgrade_iff_applied CHECK ((direction = 'UPGRADE') = (status = 'APPLIED')),
    CONSTRAINT plan_change_scheduled_has_no_charge CHECK (
        status = 'APPLIED' OR (proration_cents = 0 AND order_id IS NULL))
);

-- At most one change waiting for the period end per subscription.
CREATE UNIQUE INDEX plan_change_one_scheduled_idx ON plan_change (subscription_id) WHERE status = 'SCHEDULED';
CREATE INDEX plan_change_customer_id_idx ON plan_change (customer_id);
