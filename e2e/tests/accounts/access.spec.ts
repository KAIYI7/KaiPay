import { createPayment, expect, menu, paymentStatus, send, signIn, test } from '../../support';

test("a merchant can't see another merchant's payment, not even with its address", async ({ merchant, person }) => {
  const [first, second] = [await merchant(), await merchant()];
  const [owner, stranger] = [await person(), await person()];
  await signIn(owner, first);
  const payment = await createPayment(owner.page, '50.00');
  await expect(paymentStatus(owner.page, 'AUTHORIZED')).toBeVisible();

  await signIn(stranger, second);
  await menu(stranger.page, 'Payments').click();
  await expect(stranger.page.getByText('No matching payments found')).toBeVisible();
  await stranger.page.goto(`/payments/${payment}`);
  await expect(stranger.page.getByRole('heading', { name: 'Payment Not Found' })).toBeVisible();
  await expect(stranger.page.getByRole('main')).not.toContainText('RM 50.00');

  // The pages hide it, and KaiPay itself refuses it: for the stranger's own merchant and in the owner's name.
  const read = (from: typeof owner, merchantId: string) =>
    send(from.page.request, 'GET', `/v1/payments/${payment}`, { headers: { 'X-Merchant-Id': merchantId } });
  expect((await read(stranger, second.merchantId)).status()).toBe(404);
  expect((await read(stranger, first.merchantId)).status()).toBe(403);
  expect((await read(owner, first.merchantId)).status()).toBe(200);
});

test("an administrator sees the diagnostics and can't act as a merchant", async ({ administrator, merchant, person }) => {
  const shopAccount = await merchant();
  const [shop, office] = [await person(), await person()];
  await signIn(shop, shopAccount);
  // The simulated bank refuses this amount for good, which leaves a dead letter.
  const payment = await createPayment(shop.page, '6666.00');
  await expect(paymentStatus(shop.page, 'FAILED')).toBeVisible();
  // It never answers for this one, which stays unfinished.
  const silent = await createPayment(shop.page, '7777.00');

  await signIn(office, await administrator());
  const { page } = office;
  await expect(page.getByRole('heading', { name: 'Outbox Stream' })).toBeVisible();
  await expect(page.getByRole('region', { name: 'Outbox events' })).toContainText('PUBLISHED');
  await menu(page, 'DLT Explorer').click();
  await page.getByLabel('Payment ID', { exact: true }).fill(payment);
  await page.getByRole('button', { name: 'Search' }).click();
  // The page asks again every three seconds, so it also shows a dead letter that arrives now.
  const letters = page.getByRole('region', { name: 'Dead letter events' }).locator('tbody tr');
  await expect(letters).toHaveCount(1);
  await expect(letters).toContainText(payment.slice(0, 8));

  await menu(page, 'Unfinished payments').click();
  const unfinished = page.getByRole('region', { name: 'Unfinished payments table' }).locator('tbody tr').filter({ hasText: silent.slice(0, 8) });
  await expect(async () => {
    await page.getByRole('button', { name: 'Refresh' }).click();
    await expect(unfinished).toContainText('No further try. The simulated provider was asked at least three times and never answered.', { timeout: 1000 });
  }).toPass({ timeout: 30_000 });

  await expect(menu(page, 'Payments')).toHaveCount(0);
  await expect(menu(page, 'Testing Sandbox')).toHaveCount(0);
  for (const address of ['/sandbox', '/payments', `/payments/${payment}`]) {
    await page.goto(address);
    await expect(page.getByText('You do not have permission to view this page.')).toBeVisible();
  }
  const { data: csrf } = await (await send(page.request, 'GET', '/v1/auth/csrf')).json() as { data: { headerName: string; token: string } };
  const headers = { 'X-Merchant-Id': shopAccount.merchantId, [csrf.headerName]: csrf.token };
  expect((await send(page.request, 'GET', `/v1/payments/${payment}`, { headers })).status()).toBe(403);
  const attempt = await send(page.request, 'POST', '/v1/payments', {
    headers: { ...headers, 'Idempotency-Key': `browser-test-${payment}` },
    data: { amountCents: 5000, currency: 'MYR', customerId: shopAccount.customerId },
  });
  expect(attempt.status()).toBe(403);
  await menu(shop.page, 'Payments').click();
  await expect(shop.page.getByText('Found 2 payments')).toBeVisible();
});
