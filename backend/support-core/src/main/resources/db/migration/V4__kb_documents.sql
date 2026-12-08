-- Knowledge base: written support policies that search_kb searches (Phase A: full-text only).
-- One row per policy document; documents are short, so each is indexed whole (no chunks yet).
-- Policy text is versioned with the schema: changing a policy means a new migration.

CREATE TABLE kb_documents (
    id         uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    slug       text        NOT NULL UNIQUE CHECK (slug ~ '^[a-z0-9]+(-[a-z0-9]+)*$'),
    title      text        NOT NULL,
    body       text        NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now(),
    -- Kept in sync by Postgres. Title words weigh more (A) than body words (B) in ts_rank.
    search     tsvector    GENERATED ALWAYS AS (
                   setweight(to_tsvector('english', title), 'A') ||
                   setweight(to_tsvector('english', body), 'B')
               ) STORED
);

CREATE INDEX kb_documents_search_idx ON kb_documents USING gin (search);

-- Example policies. Every rule is one sentence with an amount, a time window or an approver.
INSERT INTO kb_documents (slug, title, body) VALUES
('refund-policy', 'Refunds', $$Example policy for a demo SaaS. These are not real terms.
A customer can get a full refund of a PAID charge if they ask within 14 days of the charge date.
A PAID charge is not refundable if the customer asks more than 14 days after the charge date.
Duplicate charges are an exception and follow the duplicate charge policy instead.
A refund is never more than the amount of the charge it refunds.
A refund goes back to the original payment method.
A FAILED charge is never refunded, because no money was taken.
Every refund needs approval from a human support agent before it is issued.$$),

('plan-change-policy', 'Plan changes: upgrades and downgrades', $$Example policy for a demo SaaS. These are not real terms.
An upgrade to a more expensive plan takes effect immediately.
On an upgrade, the customer is charged the price difference between the two plans, prorated for the days left in the current billing period.
Example: halfway through a monthly period, an upgrade from Pro (49 USD) to Team (99 USD) is charged (99 - 49) / 2 = 25 USD.
A downgrade to a cheaper plan takes effect at the next renewal date.
A downgrade gives no refund or credit for the current billing period.
Every upgrade needs approval from a human support agent before it is applied.
A downgrade, or a change to a plan with the same price, can be applied without approval.$$),

('duplicate-charge-policy', 'Duplicate charges', $$Example policy for a demo SaaS. These are not real terms.
A duplicate charge is a second PAID charge on the same subscription, for the same amount, within 24 hours of the first.
When a duplicate charge is found, the later charge is refunded in full and the first charge stays.
Charges more than 24 hours apart are not duplicates and follow the refund policy.
A duplicate charge can be refunded at any time, even more than 14 days later.
Every duplicate charge refund needs approval from a human support agent before it is issued.$$);
