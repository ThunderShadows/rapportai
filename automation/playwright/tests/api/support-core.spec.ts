import { expect, test } from '../../fixtures/core';
import { ARJUN_ID, ARJUN_FAILED_ORDER, PRIYA_DUPLICATE_ORDER, PRIYA_ID, UNKNOWN_ID, serviceKey } from '../../support/ids';

function session(customerId: string, key = serviceKey()): Record<string, string> {
  return { 'X-Service-Key': key, 'X-Customer-Id': customerId };
}

test('health is up without a service key', async ({ core }) => {
  const response = await core.get('/actuator/health');

  expect(response.status()).toBe(200);
  expect(await response.json()).toMatchObject({ status: 'UP' });
});

test('returns the seeded customer', async ({ core }) => {
  const response = await core.get('/api/v1/me/customer', { headers: session(PRIYA_ID) });

  expect(response.status()).toBe(200);
  const body = await response.json();
  expect(body).toMatchObject({
    id: PRIYA_ID,
    email: 'priya.shah@example.com',
    name: 'Priya Shah',
  });
  expect(body.createdAt).toEqual(expect.any(String));
});

test("lists only that customer's plan", async ({ core }) => {
  const response = await core.get('/api/v1/me/subscriptions', { headers: session(PRIYA_ID) });

  expect(response.status()).toBe(200);
  const body = await response.json();
  expect(body).toHaveLength(1);
  expect(body[0]).toMatchObject({ planCode: 'pro-monthly', status: 'ACTIVE', priceCents: 4900 });
});

test('lists orders newest first', async ({ core }) => {
  const response = await core.get('/api/v1/me/orders', { headers: session(PRIYA_ID) });

  expect(response.status()).toBe(200);
  const body = await response.json();
  expect(body.map((order: { id: string }) => order.id)).toEqual([
    PRIYA_DUPLICATE_ORDER,
    '00000000-0000-4000-8000-000000000401',
  ]);
  expect(body.every((order: { amountCents: number; status: string }) => order.amountCents === 4900 && order.status === 'PAID')).toBe(true);
});

test('missing service key is a 401 problem', async ({ core }) => {
  const response = await core.get('/api/v1/me/customer', {
    headers: { 'X-Customer-Id': PRIYA_ID },
  });

  expect(response.status()).toBe(401);
  expect(response.headers()['content-type']).toContain('application/problem+json');
  expect(await response.json()).toMatchObject({ status: 401 });
});

test('wrong service key is 401', async ({ core }) => {
  const response = await core.get('/api/v1/me/customer', {
    headers: session(PRIYA_ID, 'not-the-key'),
  });

  expect(response.status()).toBe(401);
});

test('malformed customer id is 401', async ({ core }) => {
  const response = await core.get('/api/v1/me/customer', {
    headers: session('not-a-uuid'),
  });

  expect(response.status()).toBe(401);
  expect((await response.json()).detail).toContain('X-Customer-Id');
});

test('unknown customer is 404', async ({ core }) => {
  const response = await core.get('/api/v1/me/customer', { headers: session(UNKNOWN_ID) });

  expect(response.status()).toBe(404);
  expect(await response.json()).toMatchObject({ detail: 'Customer not found.' });
});

test('cross-tenant order is 403 and hides the owner', async ({ core }) => {
  const response = await core.get(`/api/v1/me/orders/${ARJUN_FAILED_ORDER}`, {
    headers: session(PRIYA_ID),
  });

  expect(response.status()).toBe(403);
  const text = await response.text();
  expect(text).toContain('Order belongs to another customer.');
  expect(text).not.toContain(ARJUN_ID);
});

test('unknown order is 404', async ({ core }) => {
  const response = await core.get(`/api/v1/me/orders/${UNKNOWN_ID}`, { headers: session(PRIYA_ID) });

  expect(response.status()).toBe(404);
  expect(await response.json()).toMatchObject({ detail: 'Order not found.' });
});

test('malformed order id is 400', async ({ core }) => {
  const response = await core.get('/api/v1/me/orders/not-a-uuid', { headers: session(PRIYA_ID) });

  expect(response.status()).toBe(400);
  expect(response.headers()['content-type']).toContain('application/problem+json');
});
