import { expect, test } from '@playwright/test';

import { SupportConsolePage } from '../../pages/support-console.page';

const DUPLICATE = 'I was charged twice for my Pro plan this month.';
const PRODUCT = 'How do I export my data to CSV?';

test('shows both services up', async ({ page }) => {
  const support = new SupportConsolePage(page);
  await support.open();

  await expect(support.agentStatus()).toHaveText('ok');
  await expect(support.supportCoreStatus()).toHaveText('up');
});

test("seeded lookup shows Priya's plan and both charges", async ({ page }) => {
  const support = new SupportConsolePage(page);
  await support.open();
  await support.choosePriya();

  await expect(support.customerName()).toHaveText('Priya Shah');
  await expect(support.customerEmail()).toHaveText('priya.shah@example.com');
  await expect(support.plan()).toHaveAttribute('data-plan-code', 'pro-monthly');
  await expect(support.orderAmounts()).toHaveCount(2);
  await expect(support.orderAmounts().nth(0)).toHaveAttribute('data-cents', '4900');
  await expect(support.orderAmounts().nth(1)).toHaveAttribute('data-cents', '4900');
});

test('empty customer id shows an error', async ({ page }) => {
  const support = new SupportConsolePage(page);
  await support.open();
  await support.lookup('');

  await expect(support.lookupError()).toHaveText('Enter a customer id.');
  await expect(support.customerName()).toBeHidden();
});

test('invalid customer id shows an error', async ({ page }) => {
  const support = new SupportConsolePage(page);
  await support.open();
  await support.lookup('not-a-uuid');

  await expect(support.lookupError()).toHaveText('That id is not a valid UUID.');
});

test('unknown customer shows an error', async ({ page }) => {
  const support = new SupportConsolePage(page);
  await support.open();
  await support.lookup('00000000-0000-4000-8000-000000009999');

  await expect(support.lookupError()).toHaveText('No customer matches that id.');
  await expect(support.customerName()).toBeHidden();
});

test('duplicate charge investigation requires approval', async ({ page }) => {
  const support = new SupportConsolePage(page);
  await support.open();
  await support.choosePriya();
  await expect(support.customerName()).toHaveText('Priya Shah');
  await support.investigate(DUPLICATE);

  await expect(support.outcome()).toHaveText('answered');
  await expect(support.recommendedAction()).toHaveAttribute('data-needs-approval', 'true');
  await expect(support.recommendedAction()).toContainText('Approval required');
  await expect(support.customerReply()).not.toContainText(/refund issued|submitting/i);
});

test('product question hands off', async ({ page }) => {
  const support = new SupportConsolePage(page);
  await support.open();
  await support.choosePriya();
  await support.investigate(PRODUCT);

  await expect(support.outcome()).toHaveText('handoff');
  await expect(support.handoffReason()).toHaveText('out_of_scope');
});

test('investigation before lookup explains that a customer is required', async ({ page }) => {
  const support = new SupportConsolePage(page);
  await support.open();
  await support.investigate(DUPLICATE);

  await expect(support.ticketError()).toHaveText('Look up a customer before running a ticket.');
});

test('lookup stays usable on a narrow viewport', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  const support = new SupportConsolePage(page);
  await support.open();

  await expect(support.lookupButton()).toBeVisible();
  const box = await support.lookupButton().boundingBox();
  expect(box?.width ?? 0).toBeGreaterThan(40);
  expect((box?.x ?? -1) + (box?.width ?? 0)).toBeLessThanOrEqual(390);
});
