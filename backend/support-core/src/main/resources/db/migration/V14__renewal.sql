-- One row per attempt to renew a subscription for its next period. The renewal job charges the plan's
-- full price at current_period_end: on success the period moves one interval (PAID); on a declined
-- charge the subscription becomes PAST_DUE and the period stays (FAILED). Each period is renewed at
-- most once: UNIQUE (subscription_id, period_end) backs up the job's own guard.

CREATE TABLE renewal (
    id              uuid        PRIMARY KEY,  -- chosen by the job; also the payment's idempotency key
    customer_id     uuid        NOT NULL REFERENCES customer (id),
    subscription_id uuid        NOT NULL,
    plan_id         uuid        NOT NULL REFERENCES plan (id),
    period_end      timestamptz NOT NULL,  -- the current_period_end being renewed
    new_period_end  timestamptz NOT NULL,  -- one interval later (where the period moved, or would have)
    amount_cents    bigint      NOT NULL CHECK (amount_cents >= 0),
    currency        text        NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    status          text        NOT NULL CHECK (status IN ('PAID', 'FAILED')),
    order_id        uuid,
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT renewal_one_per_period UNIQUE (subscription_id, period_end),
    CONSTRAINT renewal_subscription_same_customer_fkey
        FOREIGN KEY (subscription_id, customer_id) REFERENCES subscription (id, customer_id),
    CONSTRAINT renewal_order_same_customer_fkey
        FOREIGN KEY (order_id, customer_id) REFERENCES customer_order (id, customer_id),
    CONSTRAINT renewal_period_moves_forward CHECK (new_period_end > period_end),
    -- A free plan is renewed without a charge; anything else has its order (PAID or FAILED).
    CONSTRAINT renewal_order_iff_charged CHECK ((order_id IS NULL) = (amount_cents = 0)),
    CONSTRAINT renewal_free_never_fails CHECK (amount_cents > 0 OR status = 'PAID')
);

CREATE INDEX renewal_customer_id_idx ON renewal (customer_id);

-- The renewal job's claim: ACTIVE subscriptions whose period has ended.
CREATE INDEX subscription_renewal_due_idx ON subscription (current_period_end) WHERE status = 'ACTIVE';
