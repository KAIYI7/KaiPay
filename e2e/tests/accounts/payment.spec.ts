import { createPayment, expect, expectLedger, menu, paymentStatus, signIn, test } from '../../support';

test('a merchant takes a payment, captures it, refunds a part and finds balanced ledger entries', { tag: '@every-browser' }, async ({ merchant, person }) => {
  const shop = await person();
  const { page } = shop;
  await signIn(shop, await merchant());

  await createPayment(page, '50.00');
  // The outbox, Kafka and the simulated bank have to answer first. The page asks by itself.
  await expect(paymentStatus(page, 'AUTHORIZED')).toBeVisible();
  await page.getByRole('button', { name: 'Capture Funds' }).click();
  await page.getByRole('dialog', { name: 'Capture Payment Funds' }).getByRole('button', { name: 'Confirm & Capture' }).click();
  await expect(paymentStatus(page, 'CAPTURED')).toBeVisible();

  await page.getByRole('button', { name: 'Issue Refund' }).first().click();
  const refund = page.getByRole('dialog', { name: 'Issue Payment Refund' });
  await refund.getByLabel('Refund Amount (MYR)').fill('20.00');
  await refund.getByRole('button', { name: 'Process Refund' }).click();
  await expect(paymentStatus(page, 'PARTIALLY REFUNDED')).toBeVisible();
  await expect(page.getByRole('region', { name: 'Refund history table' })).toContainText('RM 20.00');

  await menu(page, 'Ledger & Accounts').click();
  // The fee is 2.9% and RM0.30. A refund gives back only the 2.9%.
  await expectLedger(page, [
    { type: 'PAYMENT_REFUND', amount: 'RM 20.00', debits: [58, 1942], credits: [2000] },
    { type: 'PAYMENT_CAPTURE', amount: 'RM 50.00', debits: [5000], credits: [175, 4825] },
  ]);
  // 48.25 from the capture without 19.42 of the refund
  await expect(page.getByText('RM 28.83', { exact: true })).toBeVisible();
});
