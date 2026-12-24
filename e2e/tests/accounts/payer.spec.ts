import { randomUUID } from 'node:crypto';
import { expect, send, signIn, test, withoutTraces, type Person } from '../../support';

const returnAddress = 'http://127.0.0.1:28281/orders/done';

/** A change that this signed-in person could make with a button. */
async function change<T>({ page }: Person, path: string, merchantId = '', data?: object): Promise<T> {
  const { data: csrf } = await (await send(page.request, 'GET', '/v1/auth/csrf')).json() as { data: { headerName: string; token: string } };
  const answer = await send(page.request, 'POST', path, {
    headers: { [csrf.headerName]: csrf.token, ...(merchantId && { 'X-Merchant-Id': merchantId }) }, data,
  });
  if (!answer.ok()) throw new Error(`${path} answered ${answer.status()}`);
  return (await answer.json() as { data: T }).data;
}

test("a payer opens the merchant's private link, pays once and goes back to the shop", async ({ administrator, merchant, person, playwright }) => {
  const account = await merchant();
  const [shop, office, payer] = [await person(), await person(), await person()];
  await signIn(shop, account);
  await signIn(office, await administrator());
  const request = await change<{ id: string }>(shop, '/v1/merchant-integration/return-url', account.merchantId, { url: returnAddress });
  await change(office, `/v1/admin/return-urls/${request.id}/approve`);

  // The merchant's server: no browser, no session, only its key.
  const reference = randomUUID();
  let link = '';
  const { credential } = await change<{ credential: string }>(shop, '/v1/merchant-integration/keys', account.merchantId);
  const server = await playwright.request.newContext({ extraHTTPHeaders: { Authorization: `Bearer ${credential}` } });
  const payment = async () => {
    const answer = await send(server, 'GET', `/v1/integrations/payments/${reference}`);
    return answer.ok() ? (await answer.json() as { data: { status: string } }).data.status : answer.status();
  };
  await withoutTraces(shop.page, 'Asking for a payment link', async () => {
    const answer = await send(server, 'PUT', `/v1/integrations/checkouts/${reference}`, { data: { amountCents: 4800, currency: 'MYR' } });
    link = (await answer.json() as { data: { checkoutUrl: string } }).data.checkoutUrl;
  });

  // No recording for the payer, because it would show the address of the page, and that is the private link.
  const { page } = payer;
  await withoutTraces(page, 'Opening the payment link', async () => {
    await page.goto(link);
    await expect(page.getByRole('heading', { name: account.merchantName })).toBeVisible();
  });
  await expect(page.getByText('RM 48.00', { exact: true })).toBeVisible();
  const back = page.getByRole('link', { name: `Back to ${account.merchantName}` });
  await expect(back).toBeVisible();
  expect(await payment()).toBe(404);

  await page.getByRole('button', { name: 'Pay RM 48.00 · simulated' }).click();
  await expect(page.getByRole('heading', { name: 'Simulated payment approved.' })).toBeVisible();
  expect(await payment()).toBe('AUTHORIZED');

  await back.click();
  await expect(page.getByRole('heading', { name: "The merchant's own shop" })).toBeVisible();
  await expect(page).toHaveURL(`${returnAddress}?reference=${reference}`);
  await withoutTraces(page, 'Going back to the payment page, to find the result and nothing to pay again,', async () => {
    await page.goBack();
    await expect(page.getByRole('heading', { name: 'Simulated payment approved.' })).toBeVisible();
    await expect(page.getByRole('button', { name: /^Pay / })).toHaveCount(0);
  });
  await server.dispose();
});
