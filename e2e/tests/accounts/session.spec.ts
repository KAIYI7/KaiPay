import { createPayment, expect, menu, paymentStatus, send, signIn, test } from '../../support';

const shop = 'http://127.0.0.1:28281/';

test('after signing out, neither the back button nor an old tab shows any data', async ({ merchant, person }) => {
  const account = await merchant();
  const user = await person();
  const { page, context } = user;
  await signIn(user, account);
  const read = async (payment: string) =>
    (await send(user.session(), 'GET', `/v1/payments/${payment}`, { headers: { 'X-Merchant-Id': account.merchantId } })).status();
  const payment = await createPayment(page, '50.00');
  await expect(paymentStatus(page, 'AUTHORIZED')).toBeVisible();

  // One tab stays on the payment, and one has gone on to another site.
  const [open, left] = [await context.newPage(), await context.newPage()];
  for (const tab of [open, left]) {
    await tab.goto(`/payments/${payment}`);
    await expect(tab.getByRole('heading', { name: 'Payment details' })).toBeVisible();
  }
  await left.goto(shop);
  await menu(page, 'Payments').click();
  await expect(page.getByText('Found 1 payments')).toBeVisible();

  expect(await read(payment)).toBe(200);

  await page.getByRole('button', { name: 'Sign out' }).click();
  const signedOut = async (tab: typeof page) => {
    await expect(tab.getByRole('heading', { name: 'Sign in to KaiPay' })).toBeVisible();
    for (const text of [payment, 'RM 50.00', account.merchantName, account.username]) {
      await expect(tab.locator('body')).not.toContainText(text);
    }
  };
  await signedOut(page);
  await signedOut(open);
  await page.goBack();
  await expect(page).toHaveURL(`/payments/${payment}`);
  await signedOut(page);
  await left.goBack();
  await expect(left).toHaveURL(`/payments/${payment}`);
  await signedOut(left);
  await open.reload();
  await signedOut(open);

  // KaiPay itself has ended the session: a copy of its cookie from before is worth nothing.
  expect(await read(payment)).toBe(401);
});
