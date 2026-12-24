import { randomUUID } from 'node:crypto';
import { expect, menu, signIn, test } from '../../support';

test('a merchant switches to Simplified Chinese and back, and an error follows', async ({ merchant, person }) => {
  const account = await merchant();
  const user = await person();
  const { page } = user;
  await signIn(user, account);
  await page.getByLabel('Language').selectOption('简体中文');
  await expect(page.locator('html')).toHaveAttribute('lang', 'zh-CN');
  await menu(page, '支付').click();
  await expect(page.getByRole('heading', { name: '支付查询' })).toBeVisible();

  // KaiPay answers with a code, for which the page has the Chinese text. A new page load keeps the language.
  const unknown = randomUUID();
  await page.goto(`/payments/${unknown}`);
  await expect(page.getByRole('heading', { name: '找不到支付' })).toBeVisible();
  await expect(page.getByText('找不到此商户的支付。')).toBeVisible();

  await page.getByLabel('语言').selectOption('English');
  await expect(page.locator('html')).toHaveAttribute('lang', 'en');
  await expect(page.getByRole('heading', { name: 'Payment Not Found' })).toBeVisible();
  await expect(page.getByText(`Payment ${unknown} not found for merchant ${account.merchantId}`)).toBeVisible();
  await expect(page.getByText('找不到此商户的支付。')).toHaveCount(0);
});
