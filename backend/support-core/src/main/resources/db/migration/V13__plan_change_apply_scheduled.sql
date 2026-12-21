-- A SCHEDULED downgrade or same-price change is applied by a job once its effective_at has passed:
-- the job changes the subscription's plan and marks the row APPLIED with applied_at. A due change that
-- can no longer be applied (the subscription is not ACTIVE/TRIALING, or its plan is not the change's
-- from-plan any more) is marked SKIPPED with a reason instead, so it is not retried forever.

ALTER TABLE plan_change ADD COLUMN applied_at timestamptz;
ALTER TABLE plan_change ADD COLUMN skip_reason text;

-- Rows applied before this migration are upgrades applied at once: they took effect at effective_at.
UPDATE plan_change SET applied_at = effective_at WHERE status = 'APPLIED';

ALTER TABLE plan_change DROP CONSTRAINT plan_change_status_check;
ALTER TABLE plan_change ADD CONSTRAINT plan_change_status_check
    CHECK (status IN ('APPLIED', 'SCHEDULED', 'SKIPPED'));

-- Was: upgrade <=> APPLIED. Now only one way: an upgrade is always APPLIED (never scheduled or
-- skipped); a downgrade or same-price change may become APPLIED through the job.
ALTER TABLE plan_change DROP CONSTRAINT plan_change_upgrade_iff_applied;
ALTER TABLE plan_change ADD CONSTRAINT plan_change_upgrade_iff_applied
    CHECK (direction <> 'UPGRADE' OR status = 'APPLIED');

-- Was: only an APPLIED row can carry a charge. Now: only an upgrade can. A scheduled row still has none.
ALTER TABLE plan_change DROP CONSTRAINT plan_change_scheduled_has_no_charge;
ALTER TABLE plan_change ADD CONSTRAINT plan_change_scheduled_has_no_charge
    CHECK (direction = 'UPGRADE' OR (proration_cents = 0 AND order_id IS NULL));

ALTER TABLE plan_change ADD CONSTRAINT plan_change_applied_at_iff_applied
    CHECK ((status = 'APPLIED') = (applied_at IS NOT NULL));
ALTER TABLE plan_change ADD CONSTRAINT plan_change_skip_reason_iff_skipped
    CHECK ((status = 'SKIPPED') = (skip_reason IS NOT NULL));
ALTER TABLE plan_change ADD CONSTRAINT plan_change_skip_reason_known
    CHECK (skip_reason IN ('subscription_not_changeable', 'plan_changed'));

-- What the job looks for: SCHEDULED rows by effective_at.
CREATE INDEX plan_change_due_idx ON plan_change (effective_at) WHERE status = 'SCHEDULED';
