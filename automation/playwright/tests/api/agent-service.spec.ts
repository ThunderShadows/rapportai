import { expect, test } from '@playwright/test';

import { PRIYA_DUPLICATE_ORDER, PRIYA_ID, UNKNOWN_ID } from '../../support/ids';

test('healthz is ok', async ({ request }) => {
  const response = await request.get('/healthz');

  expect(response.status()).toBe(200);
  expect(await response.json()).toEqual({ status: 'ok' });
});

test('duplicate charge ticket recommends an approval-gated refund', async ({ request }) => {
  const response = await request.post('/api/v1/tickets/run', {
    data: {
      ticket_id: 'T-PW-1',
      customer_id: PRIYA_ID,
      text: 'I was charged twice for my Pro plan this month.',
    },
  });

  expect(response.status()).toBe(200);
  const body = await response.json();
  expect(body.outcome).toBe('answered');
  expect(body.handoff_reason).toBeNull();
  expect(body.draft.recommended_actions[0]).toMatchObject({
    action: 'issue_refund',
    needs_approval: true,
    order_id: PRIYA_DUPLICATE_ORDER,
    amount_cents: 4900,
  });
  expect(String(body.draft.customer_reply).toLowerCase()).not.toContain('refund issued');
  expect(body.trace.join(' ')).toContain('tool:get_orders');
});

test('product question hands off', async ({ request }) => {
  const response = await request.post('/api/v1/tickets/run', {
    data: {
      ticket_id: 'T-PW-2',
      customer_id: PRIYA_ID,
      text: 'How do I export my data to CSV?',
    },
  });

  expect(response.status()).toBe(200);
  expect(await response.json()).toMatchObject({ outcome: 'handoff', handoff_reason: 'out_of_scope' });
});

test('unknown customer hands off on the tool error', async ({ request }) => {
  const response = await request.post('/api/v1/tickets/run', {
    data: {
      ticket_id: 'T-PW-3',
      customer_id: UNKNOWN_ID,
      text: 'I was charged twice for my Pro plan.',
    },
  });

  expect(response.status()).toBe(200);
  expect(await response.json()).toMatchObject({ outcome: 'handoff', handoff_reason: 'tool_not_found' });
});

test('malformed ticket is 422', async ({ request }) => {
  const response = await request.post('/api/v1/tickets/run', { data: { ticket_id: 'T-PW-bad' } });

  expect(response.status()).toBe(422);
});
