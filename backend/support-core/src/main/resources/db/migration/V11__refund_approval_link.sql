-- Links a refund to the ticket and the approval it carried out. Both are nullable: an automatic
-- refund under the policy limit (Phase B) has no approval. In Phase A the refund endpoint always
-- sets both. At most one refund per approval; both links stay within one customer.
ALTER TABLE approval ADD CONSTRAINT approval_id_customer_key UNIQUE (id, customer_id);

ALTER TABLE refund
    ADD COLUMN ticket_id   text,
    ADD COLUMN approval_id uuid,
    ADD CONSTRAINT refund_one_per_approval UNIQUE (approval_id),
    ADD CONSTRAINT refund_ticket_same_customer_fkey
        FOREIGN KEY (ticket_id, customer_id) REFERENCES ticket (id, customer_id),
    ADD CONSTRAINT refund_approval_same_customer_fkey
        FOREIGN KEY (approval_id, customer_id) REFERENCES approval (id, customer_id),
    ADD CONSTRAINT refund_approval_has_ticket CHECK ((approval_id IS NULL) = (ticket_id IS NULL));
