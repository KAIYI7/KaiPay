import { change, createPayment, expect, expectUsable, paymentStatus, signIn, test, type Person } from '../../support';

const phone = { width: 360, height: 740 };

/** Opens each page, waits for a text or a table that it shows once it has its data, and checks it in every language it has. */
async function look({ page }: Person, pages: [address: string, shown: string | RegExp][], translated: boolean) {
  await page.setViewportSize(phone);
  for (const [address, shown] of pages) {
    await test.step(address, async () => {
      await page.goto(address);
      await expect(page.getByRole('main').getByText(shown).or(page.getByRole('region', { name: shown })).filter({ visible: true }).first()).toBeVisible();
      await expectUsable(page);
      if (!translated) return;
      await page.getByLabel('Language').selectOption('简体中文');
      await expect(page.locator('html')).toHaveAttribute('lang', 'zh-CN');
      await expectUsable(page);
      await page.getByLabel('语言').selectOption('English');
    });
  }
}

test('every merchant page can be used on a phone, in both languages', async ({ merchant, person }) => {
  test.setTimeout(120_000);
  const { page: signedOut } = await person({ viewport: phone });
  for (const [address, button] of [['/', 'Sign in'], ['/setup', 'Set password']]) {
    await signedOut.goto(address);
    await expect(signedOut.getByRole('button', { name: button })).toBeVisible();
    await expectUsable(signedOut);
  }

  const account = await merchant();
  const shop = await person();
  const { page } = shop;

  await signIn(shop, account);
  await change(shop, '/v1/merchant-integration/keys', account.merchantId);
  const payment = await createPayment(page, '50.00');
  await page.getByRole('button', { name: 'Capture Funds' }).click();
  await page.getByRole('button', { name: 'Confirm & Capture' }).click();
  await expect(paymentStatus(page, 'CAPTURED')).toBeVisible();
  await look(shop, [
    ['/dashboard', 'Recent payments table'],
    ['/payments', payment.slice(0, 8)],
    [`/payments/${payment}`, 'No refunds recorded for this payment'],
    ['/checkout-simulator', 'KaiPay test instrument'],
    ['/sandbox', 'Submit Payment (HTTP POST)'],
    ['/integration', 'API keys table'],
    ['/webhooks', 'No deliveries match this view.'],
    ['/applications', 'Submit application'],
    ['/ledger', /^Ledger journals$/],
    ['/payouts', 'No payouts yet.'],
    ['/reconciliation', 'No operator-created reports.'],
  ], true);
});

test('every administrator page can be used on a phone', async ({ administrator, merchant, person }) => {
  test.setTimeout(120_000);
  const [shop, office] = [await person(), await person()];
  await signIn(shop, await merchant());
  await createPayment(shop.page, '50.00');
  await signIn(office, await administrator());
  await change(office, '/v1/admin/invitations', '', { username: `guest-${Date.now()}` });
  // Other tests use the same installation, so most lists can be empty or not.
  await look(office, [
    ['/events/outbox', /^Outbox events$/],
    ['/events/dlt', /^(No Dead Letter Events Found|Dead letter events)$/],
    ['/events/unfinished', /^(Every payment has a final result|Unfinished payments table)/],
    ['/admin/payouts', 'Operator diagnostics'],
    ['/admin/reconciliation', 'Operator diagnostics'],
    ['/admin/applications', /^(No applications yet|Applications table)/],
    ['/admin/invitations', 'Invitations table'],
    ['/admin/callbacks', /^(No callbacks yet|Callbacks table)/],
    ['/admin/return-urls', /^(No return addresses yet|Return addresses table)/],
    ['/ledger', /^(No financial journals found|Ledger journals)$/],
  ], false);
});
