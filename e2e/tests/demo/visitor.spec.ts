import type { Page } from '@playwright/test';
import { expect, expectLedger, menu, paymentStatus, test, type Person } from '../../support';

/** Starts a sandbox with the one button and returns the name of its made-up shop. */
async function start({ page, follow }: Person): Promise<string> {
  await follow();
  await page.goto('/');
  await expect(page.getByRole('heading', { name: 'Try KaiPay' })).toBeVisible();
  await page.getByRole('button', { name: 'Try the demo' }).click();
  await expect(page.getByRole('heading', { name: 'Checkout simulator' })).toBeVisible();
  return page.getByText('Pay to', { exact: true }).locator('xpath=following-sibling::p').innerText();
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
  await refund.getByLabel('Refund Amount (MYR)').fill('20.00');
  await refund.getByRole('button', { name: 'Process Refund' }).click();
  await expect(paymentStatus(page, 'PARTIALLY REFUNDED')).toBeVisible();
  await check();
  return new URL(page.url()).pathname;
}

const entries = [
  { type: 'PAYMENT_REFUND', amount: 'RM 20.00', debits: [58, 1942], credits: [2000] },
  { type: 'PAYMENT_CAPTURE', amount: 'RM 50.00', debits: [5000], credits: [175, 4825] },
];

test('a visitor of the public demo pays, refunds and sees the ledger, and a second visitor has a shop of their own', { tag: '@every-browser' }, async ({ person }) => {
  const [first, second] = [await person(), await person()];
  const shop = await start(first);
  const address = await payAndRefund(first.page);
  await menu(first.page, 'Ledger & Accounts').click();
  await expectLedger(first.page, entries);

  expect(await start(second)).not.toBe(shop);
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

test('the public demo works on a phone', { tag: '@every-browser' }, async ({ browserName, person }) => {
  // Playwright can't make Firefox a phone, only a small window with touch.
  const phone = { width: 390, height: 844 };
  const visitor = await person({ viewport: phone, hasTouch: true, isMobile: browserName !== 'firefox' });
  const { page } = visitor;
  // Not compared with the window's width, because Chromium makes a phone's window as wide as the page.
  const fits = async () => {
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth), { message: 'The page is wider than the phone' })
      .toBeLessThanOrEqual(phone.width);
  };
  await start(visitor);
  await fits();
  // Nobody should have to scroll to find it.
  await expect(page.getByRole('button', { name: 'Pay RM 50.00 · simulated' })).toBeInViewport();
  await payAndRefund(page, fits);
  await expect(menu(page, 'Ledger & Accounts')).toBeHidden();
  await page.getByRole('button', { name: 'Toggle navigation' }).click();
  await menu(page, 'Ledger & Accounts').click();
  await expectLedger(page, entries);
  await fits();
});
