-- Handoff queue: a ticket the agent passed to a human, with the reason and a short summary.
-- One handoff per ticket for now (idempotency key ticket + escalate_to_human + ticket). There is no
-- status column yet: nothing reads or works the queue so far; the console adds OPEN/CLAIMED/RESOLVED.

-- Lets handoff reference (ticket, customer) as a pair, so the database itself refuses a handoff
-- recorded for another customer's ticket (same pattern as refund_order_same_customer_fkey).
ALTER TABLE ticket ADD CONSTRAINT ticket_id_customer_key UNIQUE (id, customer_id);

CREATE TABLE handoff (
    id          uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id uuid        NOT NULL REFERENCES customer (id),
    ticket_id   text        NOT NULL,
    -- The agent's handoff reasons; keep in sync with HandoffReasons.java and the agent's HandoffReason.
    reason      text        NOT NULL CHECK (reason IN (
                    'out_of_scope', 'unknown_tool', 'empty_answer', 'step_limit',
                    'llm_unavailable', 'llm_error',
                    'unsupported_claim', 'unsupported_citation', 'no_policy',
                    'tool_invalid_input', 'tool_unauthorized', 'tool_forbidden', 'tool_not_found',
                    'tool_backend_error', 'tool_conflict')),
    -- Characters (code points), the same unit the agent cuts by.
    summary     text        NOT NULL CHECK (summary ~ '\S' AND char_length(summary) <= 1000),
    created_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT handoff_ticket_same_customer_fkey
        FOREIGN KEY (ticket_id, customer_id) REFERENCES ticket (id, customer_id)
);

CREATE INDEX handoff_customer_id_idx ON handoff (customer_id);
CREATE INDEX handoff_ticket_id_idx ON handoff (ticket_id);
