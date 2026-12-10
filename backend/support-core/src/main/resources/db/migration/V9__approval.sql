-- Approvals: a refund or plan change the agent proposed, waiting for a person's decision.
-- params holds the exact proposed action (validated per action in support-core) and request_hash
-- binds it: the later write must match the hash of what was approved.

ALTER TABLE idempotency_keys DROP CONSTRAINT idempotency_keys_action_check;
ALTER TABLE idempotency_keys ADD CONSTRAINT idempotency_keys_action_check CHECK (action IN (
    'add_note', 'issue_refund', 'change_plan', 'cancel_subscription', 'escalate_to_human',
    'request_approval'));

CREATE TABLE approval (
    id            uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id   uuid        NOT NULL REFERENCES customer (id),
    ticket_id     text        NOT NULL,
    action        text        NOT NULL CHECK (action IN ('issue_refund', 'change_plan')),
    -- The order (issue_refund) or subscription (change_plan) in params; also the idempotency target.
    target_id     text        NOT NULL CHECK (target_id ~ '\S' AND length(target_id) <= 128),
    params        jsonb       NOT NULL CHECK (jsonb_typeof(params) = 'object'),
    request_hash  bytea       NOT NULL CHECK (octet_length(request_hash) = 32),  -- SHA-256
    status        text        NOT NULL DEFAULT 'PENDING'
                              CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'EXPIRED', 'EXECUTED')),
    -- Why the agent asks, and the policy it cites. Shown to the approver; not part of the hash.
    reason        text        NOT NULL CHECK (reason ~ '\S' AND char_length(reason) <= 1000),
    policy        text        NOT NULL CHECK (policy ~ '\S' AND length(policy) <= 128),
    decided_by    text,
    decided_at    timestamptz,
    decision_note text,
    expires_at    timestamptz NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT approval_ticket_same_customer_fkey
        FOREIGN KEY (ticket_id, customer_id) REFERENCES ticket (id, customer_id),
    -- A person decided APPROVED and REJECTED (and so EXECUTED); PENDING and EXPIRED have no decider.
    CONSTRAINT approval_decided_iff_decision CHECK (
        (status IN ('APPROVED', 'REJECTED', 'EXECUTED')) = (decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT approval_expires_after_creation CHECK (expires_at > created_at)
);

-- One open approval (PENDING or APPROVED) per customer, ticket, action and target. A PENDING row
-- past expires_at still counts as open until something marks it EXPIRED.
CREATE UNIQUE INDEX approval_one_open_idx ON approval (customer_id, ticket_id, action, target_id)
    WHERE status IN ('PENDING', 'APPROVED');
CREATE INDEX approval_customer_id_idx ON approval (customer_id);
