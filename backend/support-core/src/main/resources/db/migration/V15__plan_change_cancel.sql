-- Cancelling a scheduled plan change. A person approves the cancel (cancel_plan_change, always
-- approval); carrying it out turns the SCHEDULED row into CANCELED. The row is kept, not deleted, so
-- the history shows what was scheduled, when it was cancelled and which approval allowed it.

ALTER TABLE plan_change DROP CONSTRAINT plan_change_status_check;
ALTER TABLE plan_change ADD CONSTRAINT plan_change_status_check
    CHECK (status IN ('APPLIED', 'CANCELED', 'SCHEDULED', 'SKIPPED'));

ALTER TABLE plan_change ADD COLUMN canceled_at timestamptz;
ALTER TABLE plan_change ADD COLUMN cancel_approval_id uuid;

-- A CANCELED row has both its time and its approval; no other row has either.
ALTER TABLE plan_change ADD CONSTRAINT plan_change_canceled_iff CHECK (
    (status = 'CANCELED') = (canceled_at IS NOT NULL)
    AND (status = 'CANCELED') = (cancel_approval_id IS NOT NULL));

-- The approval is the same customer's, and one approval cancels one change.
ALTER TABLE plan_change ADD CONSTRAINT plan_change_cancel_approval_same_customer_fkey
    FOREIGN KEY (cancel_approval_id, customer_id) REFERENCES approval (id, customer_id);
ALTER TABLE plan_change ADD CONSTRAINT plan_change_one_cancel_per_approval UNIQUE (cancel_approval_id);

-- An upgrade is never CANCELED: plan_change_upgrade_iff_applied (V13) already keeps every upgrade APPLIED.

ALTER TABLE approval DROP CONSTRAINT approval_action_check;
ALTER TABLE approval ADD CONSTRAINT approval_action_check
    CHECK (action IN ('issue_refund', 'change_plan', 'cancel_plan_change'));

ALTER TABLE idempotency_keys DROP CONSTRAINT idempotency_keys_action_check;
ALTER TABLE idempotency_keys ADD CONSTRAINT idempotency_keys_action_check CHECK (action IN (
    'add_note', 'issue_refund', 'change_plan', 'cancel_subscription', 'escalate_to_human',
    'request_approval', 'cancel_plan_change'));
