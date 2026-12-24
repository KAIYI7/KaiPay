import type { Page } from '@playwright/test';
import { createPayment, expect, menu, paymentStatus, send, signIn, test } from '../../support';

const shop = 'http://127.0.0.1:28281/';
interface Notes { shown?: boolean }

test('after signing out, neither the back button nor an old tab shows any data', async ({ merchant, person }) => {
  const account = await merchant();
  const user = await person();
  const { page, context } = user;
  await signIn(user, account);
  const payment = await createPayment(page, '50.00');
  await expect(paymentStatus(page, 'AUTHORIZED')).toBeVisible();

  // Each page notes whether the payment was ever on it, also only for a moment.
  await context.addInitScript((id) => {
    const notes = window as unknown as Notes;
    new MutationObserver(() => { notes.shown ||= !!document.body?.textContent?.includes(id); })
      .observe(document, { childList: true, characterData: true, subtree: true });
  }, payment);
  const shown = (tab: Page) => tab.evaluate(() => !!(window as unknown as Notes).shown);

  // One tab stays on the payment, and one has gone on to another site.
  const [open, left] = [await context.newPage(), await context.newPage()];
  for (const tab of [page, open, left]) {
    await tab.goto(`/payments/${payment}`);
    await expect(tab.getByRole('heading', { name: 'Payment details' })).toBeVisible();
    await expect.poll(() => shown(tab)).toBe(true);
  }
  await left.goto(shop);
  await menu(page, 'Payments').click();
  await expect(page.getByText('Found 1 payments')).toBeVisible();

  await page.getByRole('button', { name: 'Sign out' }).click();
  const signedOut = async (tab: Page) => {
    await expect(tab.getByRole('heading', { name: 'Sign in to KaiPay' })).toBeVisible();
    // The form is there at once, and its button works when KaiPay has ended the session.
    await expect(tab.getByRole('button', { name: 'Sign in' })).toBeEnabled();
    for (const text of [payment, 'RM 50.00', account.merchantName, account.username]) {
      await expect(tab.locator('body')).not.toContainText(text);
    }
  };
  await signedOut(page);
  await signedOut(open);
  // From here on, the payment may not come back.
  for (const tab of [page, open]) await tab.evaluate(() => { (window as unknown as Notes).shown = false; });
  // "page" goes back inside the pages, and "left" loads them again.
  for (const tab of [page, left]) {
    await tab.goBack();
    await expect(tab).toHaveURL(`/payments/${payment}`);
    await signedOut(tab);
    expect(await shown(tab)).toBe(false);
  }
  expect(await shown(open)).toBe(false);
  await open.reload();
  await signedOut(open);
  expect(await shown(open)).toBe(false);

  const read = await send(page.request, 'GET', `/v1/payments/${payment}`, { headers: { 'X-Merchant-Id': account.merchantId } });
  expect(read.status()).toBe(401);
});
