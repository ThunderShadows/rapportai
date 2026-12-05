import { test as base, expect, type APIRequestContext } from '@playwright/test';

import { coreUrl } from '../support/ids';

type Fixtures = { core: APIRequestContext };

export const test = base.extend<Fixtures>({
  core: async ({ playwright }, use) => {
    const context = await playwright.request.newContext({
      baseURL: coreUrl(),
      extraHTTPHeaders: { Accept: 'application/json' },
    });
    await use(context);
    await context.dispose();
  },
});

export { expect };
