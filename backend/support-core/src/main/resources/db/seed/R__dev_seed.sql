-- Development seed. Loaded by Flyway only with the "dev" profile (application-dev.yml);
-- never in tests or production. Fixed IDs + ON CONFLICT DO NOTHING make it safe to re-run.
--
-- Billing cases used by the demo tickets:
--   priya.shah@example.com    duplicate charge: two identical PAID orders minutes apart
--   arjun.mehta@example.com   failed renewal: subscription PAST_DUE, latest order FAILED
--   lena.fischer@example.com  proration confusion: upgraded Pro -> Team mid-cycle, full + prorated charge
--   sam.okafor@example.com    nothing wrong (control)
--   mei.tanaka@example.com    canceled subscription, nothing wrong (control)

INSERT INTO plan (id, code, name, price_cents, currency, billing_interval) VALUES
    ('00000000-0000-4000-8000-000000000201', 'basic-monthly', 'Basic',  900, 'USD', 'MONTH'),
    ('00000000-0000-4000-8000-000000000202', 'pro-monthly',   'Pro',   4900, 'USD', 'MONTH'),
    ('00000000-0000-4000-8000-000000000203', 'team-monthly',  'Team',  9900, 'USD', 'MONTH')
ON CONFLICT DO NOTHING;

INSERT INTO customer (id, email, name, created_at) VALUES
    ('00000000-0000-4000-8000-000000000101', 'priya.shah@example.com',   'Priya Shah',   now() - interval '200 days'),
    ('00000000-0000-4000-8000-000000000102', 'arjun.mehta@example.com',  'Arjun Mehta',  now() - interval '120 days'),
    ('00000000-0000-4000-8000-000000000103', 'lena.fischer@example.com', 'Lena Fischer', now() - interval '90 days'),
    ('00000000-0000-4000-8000-000000000104', 'sam.okafor@example.com',   'Sam Okafor',   now() - interval '60 days'),
    ('00000000-0000-4000-8000-000000000105', 'mei.tanaka@example.com',   'Mei Tanaka',   now() - interval '300 days')
ON CONFLICT DO NOTHING;

INSERT INTO subscription (id, customer_id, plan_id, status, current_period_end, created_at) VALUES
    ('00000000-0000-4000-8000-000000000301', '00000000-0000-4000-8000-000000000101',
     '00000000-0000-4000-8000-000000000202', 'ACTIVE',   now() + interval '28 days', now() - interval '200 days'),
    ('00000000-0000-4000-8000-000000000302', '00000000-0000-4000-8000-000000000102',
     '00000000-0000-4000-8000-000000000202', 'PAST_DUE', now() - interval '3 days',  now() - interval '120 days'),
    ('00000000-0000-4000-8000-000000000303', '00000000-0000-4000-8000-000000000103',
     '00000000-0000-4000-8000-000000000203', 'ACTIVE',   now() + interval '20 days', now() - interval '90 days'),
    ('00000000-0000-4000-8000-000000000304', '00000000-0000-4000-8000-000000000104',
     '00000000-0000-4000-8000-000000000201', 'ACTIVE',   now() + interval '15 days', now() - interval '60 days'),
    ('00000000-0000-4000-8000-000000000305', '00000000-0000-4000-8000-000000000105',
     '00000000-0000-4000-8000-000000000202', 'CANCELED', now() - interval '30 days', now() - interval '300 days')
ON CONFLICT DO NOTHING;

INSERT INTO customer_order (id, customer_id, subscription_id, amount_cents, currency, status, created_at) VALUES
    -- Priya: duplicate charge for the same renewal
    ('00000000-0000-4000-8000-000000000401', '00000000-0000-4000-8000-000000000101',
     '00000000-0000-4000-8000-000000000301', 4900, 'USD', 'PAID',   now() - interval '2 days'),
    ('00000000-0000-4000-8000-000000000402', '00000000-0000-4000-8000-000000000101',
     '00000000-0000-4000-8000-000000000301', 4900, 'USD', 'PAID',   now() - interval '2 days' + interval '3 minutes'),
    -- Arjun: last month paid, this month's renewal failed
    ('00000000-0000-4000-8000-000000000403', '00000000-0000-4000-8000-000000000102',
     '00000000-0000-4000-8000-000000000302', 4900, 'USD', 'PAID',   now() - interval '33 days'),
    ('00000000-0000-4000-8000-000000000404', '00000000-0000-4000-8000-000000000102',
     '00000000-0000-4000-8000-000000000302', 4900, 'USD', 'FAILED', now() - interval '3 days'),
    -- Lena: full Pro charge, then a prorated charge for the mid-cycle upgrade to Team
    ('00000000-0000-4000-8000-000000000405', '00000000-0000-4000-8000-000000000103',
     '00000000-0000-4000-8000-000000000303', 4900, 'USD', 'PAID',   now() - interval '20 days'),
    ('00000000-0000-4000-8000-000000000406', '00000000-0000-4000-8000-000000000103',
     '00000000-0000-4000-8000-000000000303', 2500, 'USD', 'PAID',   now() - interval '10 days'),
    -- Controls
    ('00000000-0000-4000-8000-000000000407', '00000000-0000-4000-8000-000000000104',
     '00000000-0000-4000-8000-000000000304',  900, 'USD', 'PAID',   now() - interval '15 days'),
    ('00000000-0000-4000-8000-000000000408', '00000000-0000-4000-8000-000000000105',
     '00000000-0000-4000-8000-000000000305', 4900, 'USD', 'PAID',   now() - interval '60 days')
ON CONFLICT DO NOTHING;

-- The demo tickets (agent-service/demo/tickets.json), bound to their customers.
INSERT INTO ticket (id, customer_id) VALUES
    ('T-DEMO-1', '00000000-0000-4000-8000-000000000101'),
    ('T-DEMO-2', '00000000-0000-4000-8000-000000000102'),
    ('T-DEMO-3', '00000000-0000-4000-8000-000000000103')
ON CONFLICT DO NOTHING;
