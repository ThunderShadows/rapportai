import type { Locator, Page } from '@playwright/test';

/** Read-only support console. Business rules stay in the services; this page only displays them. */
export class SupportConsolePage {
  constructor(private readonly page: Page) {}

  async open(): Promise<void> {
    await this.page.goto('/console/');
  }

  agentStatus(): Locator {
    return this.page.getByTestId('agent-status');
  }

  supportCoreStatus(): Locator {
    return this.page.getByTestId('support-core-status');
  }

  lookupButton(): Locator {
    return this.page.getByRole('button', { name: 'Look up' });
  }

  async lookup(customerId: string): Promise<void> {
    await this.page.getByLabel('Customer id').fill(customerId);
    await this.lookupButton().click();
  }

  async choosePriya(): Promise<void> {
    await this.page.getByTestId('seed-priya').click();
  }

  customerName(): Locator {
    return this.page.getByTestId('customer-name');
  }

  customerEmail(): Locator {
    return this.page.getByTestId('customer-email');
  }

  lookupError(): Locator {
    return this.page.getByTestId('lookup-error');
  }

  plan(): Locator {
    return this.page.getByTestId('plan');
  }

  orderAmounts(): Locator {
    return this.page.getByTestId('order-amount');
  }

  async investigate(text: string): Promise<void> {
    await this.page.getByLabel('Ticket text').fill(text);
    await this.page.getByRole('button', { name: 'Run investigation' }).click();
  }

  outcome(): Locator {
    return this.page.getByTestId('ticket-outcome');
  }

  handoffReason(): Locator {
    return this.page.getByTestId('handoff-reason');
  }

  customerReply(): Locator {
    return this.page.getByTestId('customer-reply');
  }

  recommendedAction(): Locator {
    return this.page.getByTestId('recommended-action');
  }

  ticketError(): Locator {
    return this.page.getByTestId('ticket-error');
  }
}
