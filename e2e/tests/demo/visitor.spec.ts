import type { Page } from '@playwright/test';
import { expect, expectLedger, expectUsable, menu, paymentStatus, test, type Person } from '../../support';

/** Starts a sandbox with the one button. */
async function start({ page, follow }: Person) {
  await follow();
  await page.goto('/');
  await expect(page.getByRole('heading', { name: 'Try KaiPay' })).toBeVisible();
  await page.getByRole('button', { name: 'Try the demo' }).click();
  await expect(page.getByRole('heading', { name: 'Checkout simulator' })).toBeVisible();
}

/** Pays and refunds a part. Returns the address of the payment. */
async function payAndRefund(page: Page, check: () => Promise<void> = async () => {}): Promise<string> {
  await page.getByRole('button', { name: 'Pay RM 50.00 · simulated' }).click();
  await expect(page.getByText('Simulated payment approved · authorized and captured')).toBeVisible();
  await check();
  await page.getByRole('link', { name: 'Manage this payment' }).click();
  await expect(paymentStatus(page, 'CAPTURED')).toBeVisible();
  await check();
  await page.getByRole('button', { name: 'Issue Refund' }).first().click();
  const refund = page.getByRole('dialog', { name: 'Issue Payment Refund' });
  await check();
  await refund.getByLabel('Refund Amount (MYR)').fill('20.00');
  await refund.getByRole('button', { name: 'Process Refund' }).click();
  await expect(paymentStatus(page, 'PARTIALLY REFUNDED')).toBeVisible();
  await expect(page.getByRole('region', { name: 'Refund history table' })).toContainText('RM 20.00');
  await check();
  return new URL(page.url()).pathname;
}

const entries = [
  { type: 'PAYMENT_REFUND', amount: 'RM 20.00', debits: [58, 1942], credits: [2000] },
  { type: 'PAYMENT_CAPTURE', amount: 'RM 50.00', debits: [5000], credits: [175, 4825] },
];

test('a visitor of the public demo pays, refunds and sees the ledger, and a second visitor has a shop of their own', { tag: '@every-browser' }, async ({ person }) => {
  const [first, second] = [await person(), await person()];
  await start(first);
  const address = await payAndRefund(first.page);
  await menu(first.page, 'Ledger & Accounts').click();
  await expectLedger(first.page, entries);

  await start(second);
  await menu(second.page, 'Payments').click();
  await expect(second.page.getByText('No matching payments found')).toBeVisible();
  await menu(second.page, 'Ledger & Accounts').click();
  await expect(second.page.getByText('No financial journals found')).toBeVisible();
  await second.page.goto(address);
  await expect(second.page.getByRole('heading', { name: 'Payment Not Found' })).toBeVisible();

  // The first visitor's shop is still there.
  await menu(first.page, 'Payments').click();
  await expect(first.page.getByText('Found 1 payments')).toBeVisible();
});

/** Safari on an iPhone zooms in on a field with text below 16px, and a finger misses a very small button. */
async function expectUsableOnPhone(page: Page) {
  await expectUsable(page);
  expect(await page.evaluate(() => {
    if (!matchMedia('(pointer: coarse)').matches) return ['This browser is not a touch device'];
    const shown = (selector: string) => [...document.querySelectorAll<HTMLElement>(selector)].filter((element) => element.checkVisibility());
    return [
      ...shown('input, select, textarea').filter((field) => parseFloat(getComputedStyle(field).fontSize) < 16),
      ...shown('button').filter((button) => button.offsetHeight < 36 || button.offsetWidth < 36),
    ].map((element) => element.getAttribute('aria-label') || element.id || element.textContent);
  })).toEqual([]);
}

test('the public demo works on a phone', { tag: '@every-browser' }, async ({ browserName, person }) => {
  // Playwright can't make Firefox a phone, only a small window with touch.
  // What an iPhone 15 shows of a page between Safari's bars.
  const phone = { width: 393, height: 659 };
  const visitor = await person({ viewport: phone, hasTouch: true, isMobile: browserName !== 'firefox' });
  const { page } = visitor;
  await page.goto('/');
  // Nobody should have to scroll to find these two buttons.
  await expect(page.getByRole('button', { name: 'Try the demo' })).toBeInViewport({ ratio: 1 });
  await expectUsableOnPhone(page);
  await start(visitor);
  await expectUsableOnPhone(page);
  await expect(page.getByRole('button', { name: 'Pay RM 50.00 · simulated' })).toBeInViewport({ ratio: 1 });
  await payAndRefund(page, () => expectUsableOnPhone(page));
  await expect(menu(page, 'Ledger & Accounts')).toBeHidden();
  await page.getByRole('button', { name: 'Toggle navigation' }).click();
  await menu(page, 'Ledger & Accounts').click();
  await expectLedger(page, entries);
  await expectUsableOnPhone(page);
  await page.getByRole('button', { name: 'Inspect' }).first().click();
  await expect(page.getByRole('dialog', { name: 'Journal details' })).toBeVisible();
  await expectUsableOnPhone(page);
});
