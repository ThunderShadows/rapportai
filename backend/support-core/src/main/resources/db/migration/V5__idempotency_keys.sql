-- Idempotency for write actions. One row per (customer, ticket, action, target): the key is
-- ticket_id + action + target_id, scoped to the session customer so one customer's key can never
-- replay another customer's stored response.
--
-- The row is inserted BEFORE the side effect (so a concurrent duplicate waits on the primary key)
-- and its response is filled by an UPDATE in the same transaction. That is why response_status and
-- response_body are nullable; the CHECK keeps them both-or-neither, and the service never commits
-- a row without them. Rows never expire: the key has business meaning (this refund for this ticket
-- and order), so expiring it would allow the same write to run again later.

CREATE TABLE idempotency_keys (
    customer_id     uuid        NOT NULL REFERENCES customer (id),
    ticket_id       text        NOT NULL CHECK (ticket_id ~ '\S' AND length(ticket_id) <= 128),
    action          text        NOT NULL CHECK (action IN ('add_note', 'issue_refund', 'change_plan',
                                                           'cancel_subscription', 'escalate_to_human')),
    target_id       text        NOT NULL CHECK (target_id ~ '\S' AND length(target_id) <= 128),
    request_hash    bytea       NOT NULL CHECK (octet_length(request_hash) = 32),  -- SHA-256
    response_status int         CHECK (response_status BETWEEN 100 AND 599),
    response_body   jsonb,
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT idempotency_keys_pkey PRIMARY KEY (customer_id, ticket_id, action, target_id),
    CONSTRAINT idempotency_keys_response_both_or_neither
        CHECK ((response_status IS NULL) = (response_body IS NULL))
);
