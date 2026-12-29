import { spawn } from 'node:child_process';
import { randomBytes, randomInt } from 'node:crypto';
import { writeFile } from 'node:fs/promises';
import AxeBuilder from '@axe-core/playwright';
import { test as base, expect, type APIRequestContext, type BrowserContext, type BrowserContextOptions, type Locator, type Page } from '@playwright/test';

export { expect };

export interface Account { username: string; password: string }
export interface MerchantAccount extends Account { merchantId: string; merchantName: string; customerId: string }

/** A person with a browser of their own: own cookies, and an own address for KaiPay's limits. */
export interface Person {
  context: BrowserContext;
  page: Page;
  /** Starts the recording for a failed test. */
  follow: () => Promise<void>;
}

interface Fixtures {
  /** Opens a new browser for one more person. */
  person: (options?: BrowserContextOptions) => Promise<Person>;
  /** A new merchant with a new user, made with KaiPay's own commands. */
  merchant: () => Promise<MerchantAccount>;
  administrator: () => Promise<Account>;
}

const container = 'kaipay-e2e-kaipay-1';
const java = 'java -XX:TieredStopAtLevel=1 -XX:+UseSerialGC -Xmx64m -Dloader.main=com.lky.kaipay';
const launcher = '-cp /app/kaipay.jar org.springframework.boot.loader.launch.PropertiesLauncher';

/**
 * Runs an operator command beside KaiPay, which has the database settings. "script" gives it the terminal that the
 * account command insists on for its hidden password.
 */
async function operator(command: string, password?: string): Promise<string> {
  const child = spawn('docker', ['exec', '-i', container, 'script', '-qec', command, '/dev/null'], { stdio: ['pipe', 'pipe', 'ignore'] });
  let output = '';
  let answered = 0;
  child.stdout.setEncoding('utf8').on('data', (text: string) => {
    output += text;
    // The command switches the echo off before it asks, so the password never comes back.
    for (; answered < (output.match(/password: /g)?.length ?? 0); answered++) child.stdin.write(`${password}\n`);
  });
  const status = await new Promise((resolve, reject) => child.on('close', resolve).on('error', reject));
  if (status !== 0) throw new Error(`An operator command failed: ${command.split(' ').slice(-3).join(' ')}`);
  return output;
}

async function account(role: 'MERCHANT' | 'ADMIN', merchantId = ''): Promise<Account> {
  const username = `${role.toLowerCase()}-${randomBytes(6).toString('hex')}`;
  const password = randomBytes(18).toString('base64url');
  await operator(`${java}.security.DemoAccountCli ${launcher} provision ${username} ${role} ${merchantId}`, password);
  return { username, password };
}

/**
 * Sends a request that the pages don't make. Playwright writes the headers of an unanswered request into its message,
 * with the session cookie or the merchant's key, so the message is replaced.
 */
export async function send(from: APIRequestContext, method: 'GET' | 'POST' | 'PUT', path: string, options: { headers?: Record<string, string>; data?: object } = {}) {
  try {
    return await from.fetch(path, { ...options, method });
  } catch {
    throw new Error(`${method} ${path} got no answer.`);
  }
}

/** A change that this signed-in person could make with a button. */
export async function change<T>({ page }: Person, path: string, merchantId = '', data?: object): Promise<T> {
  const { data: csrf } = await (await send(page.request, 'GET', '/v1/auth/csrf')).json() as { data: { headerName: string; token: string } };
  const answer = await send(page.request, 'POST', path, {
    headers: { [csrf.headerName]: csrf.token, ...(merchantId && { 'X-Merchant-Id': merchantId }) }, data,
  });
  if (!answer.ok()) throw new Error(`${path} answered ${answer.status()}`);
  return (await answer.json() as { data: T }).data;
}
/**
 * For steps with a password or a private link. Playwright writes the arguments of a failed step and the address of the
 * page into its message, and a picture of the page into the results, so both are replaced.
 */
export async function withoutTraces(page: Page, what: string, steps: () => Promise<unknown>) {
  try {
    await steps();
  } catch {
    await page.goto('about:blank').catch(() => {});
    throw new Error(`${what} did not work. The details are left out, because they can contain a secret.`);
  }
}

export const test = base.extend<Fixtures>({
  person: async ({ browser }, use, info) => {
    const people: { context: BrowserContext; following: boolean }[] = [];
    const requests: string[] = [];
    await use(async (options) => {
      const number = people.length + 1;
      // One of the 131,072 addresses that are reserved for tests between networks (RFC 2544)
      const extraHTTPHeaders = { 'X-Test-Visitor': `198.${randomInt(18, 20)}.${randomInt(256)}.${randomInt(256)}` };
      const context = await browser.newContext({ ...options, extraHTTPHeaders });
      const entry = { context, following: false };
      people.push(entry);
      // Never the query or the part after #, which can be a private link.
      context.on('response', (response) => {
        const { pathname } = new URL(response.url());
        if (pathname.startsWith('/v1/')) requests.push(`person ${number}: ${response.status()} ${response.request().method()} ${pathname}`);
      });
      const page = await context.newPage();
      return {
        context, page,
        // Pictures and steps. Snapshots would add the pages' requests with the session cookie.
        follow: async () => { entry.following = true; await context.tracing.start({ screenshots: true, snapshots: false }); },
      };
    });
    const failed = info.status !== info.expectedStatus;
    for (const [index, { context, following }] of people.entries()) {
      if (following) await context.tracing.stop(failed ? { path: info.outputPath(`person-${index + 1}.zip`) } : undefined);
    }
    if (failed) await writeFile(info.outputPath('requests.txt'), requests.join('\n'));
    await Promise.all(people.map(({ context }) => context.close()));
  },
  merchant: async ({}, use) => {
    await use(async () => {
      const merchantName = `Shop ${randomBytes(4).toString('hex')}`;
      const created = await operator(`${java}.merchant.cli.MerchantCli ${launcher} create --name '${merchantName}' --operator browser-tests --reason BROWSER_TEST`);
      const { merchantId, customerId } = JSON.parse(created.slice(created.indexOf('{'))) as { merchantId: string; customerId: string };
      return { ...(await account('MERCHANT', merchantId)), merchantId, merchantName, customerId };
    });
  },
  administrator: async ({}, use) => { await use(() => account('ADMIN')); },
});

/** Signs in as a person does. The recording starts afterwards, so it can't show the password. */
export async function signIn({ page, follow }: Person, { username, password }: Account) {
  await withoutTraces(page, 'Signing in', async () => {
    await page.goto('/');
    await page.getByLabel('Username').fill(username);
    await page.getByLabel('Password').fill(password);
    await page.getByRole('button', { name: 'Sign in' }).click();
    await expect(page.getByRole('button', { name: 'Sign out' })).toBeVisible();
  });
  await follow();
}

export const menu = (page: Page, link: string) => page.getByRole('navigation').getByRole('link', { name: link, exact: true });

/**
 * That the page isn't wider than the window, and that axe finds none of the mistakes against WCAG 2.2, levels A and AA,
 * which a program can see: contrast, names, labels, roles. The message names the places in the page without the values of
 * their attributes, which can be what somebody typed. A recording has more of the page than that, so don't use this in a
 * recorded browser while the page shows a key, a code or a password.
 */
export async function expectUsable(page: Page) {
  // Not compared with the window's own width, because Chromium makes a phone's window as wide as the page.
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth), { message: 'The page is wider than the window' })
    .toBeLessThanOrEqual(page.viewportSize()!.width);
  const { violations } = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa']).analyze();
  expect(violations.flatMap(({ id, nodes }) => nodes.map(({ target }) => `${id}: ${target.join(' ').replace(/="(?:[^"\\]|\\.)*"/g, '')}`))).toEqual([]);
}

/** Creates a payment on the Testing Sandbox page, opens it and returns its ID. */
export async function createPayment(page: Page, ringgit: string): Promise<string> {
  await menu(page, 'Testing Sandbox').click();
  await page.getByLabel('Amount (MYR)').fill(ringgit);
  await page.getByRole('button', { name: 'Submit Payment (HTTP POST)' }).click();
  await expect(page.getByText('Payment Created Successfully (HTTP 201)')).toBeVisible();
  await page.getByRole('link', { name: 'Inspect Payment' }).click();
  await expect(page.getByRole('heading', { name: 'Payment details' })).toBeVisible();
  return new URL(page.url()).pathname.split('/').pop()!;
}

/** The badge beside the title of a payment page. */
export const paymentStatus = (page: Page, status: string) => page.getByRole('main').getByText(status, { exact: true }).first();

/** The amounts of one entry's lines in sen, smallest first. */
async function readLines(dialog: Locator) {
  const rows = dialog.getByRole('region', { name: 'Journal ledger entries' }).locator('tbody tr');
  await expect(rows.first()).toBeVisible();
  const cells = await rows.evaluateAll((lines) => lines.map((line) => [...line.querySelectorAll('td')].map((cell) => cell.textContent ?? '')));
  const amounts = (column: number) => cells.map((line) => line[column]).filter((text) => /\d/.test(text))
    .map((text) => Math.round(Number(text.replace(/[^\d.]/g, '')) * 100)).sort((a, b) => a - b);
  return { debits: amounts(4), credits: amounts(5) };
}

export interface Entry { type: string; amount: string; debits: number[]; credits: number[] }

/** Opens each entry of the ledger, newest first, and compares its lines instead of believing the page's "Balanced". */
export async function expectLedger(page: Page, expected: Entry[]) {
  await expect(page.getByRole('heading', { name: 'Double-Entry Ledger & Accounts Explorer' })).toBeVisible();
  const rows = page.getByRole('region', { name: 'Ledger journals' }).locator('tbody tr');
  await expect(rows).toHaveCount(expected.length);
  for (const [index, { type, amount, debits, credits }] of expected.entries()) {
    await expect(rows.nth(index)).toContainText(type);
    // Total debits and total credits
    await expect(rows.nth(index).getByText(amount, { exact: true })).toHaveCount(2);
    await expect(rows.nth(index)).toContainText('Balanced');
    await rows.nth(index).getByRole('button', { name: 'Inspect' }).click();
    const dialog = page.getByRole('dialog', { name: 'Journal details' });
    expect(await readLines(dialog)).toEqual({ debits, credits });
    await dialog.getByRole('button', { name: 'Close', exact: true }).click();
    await expect(dialog).toBeHidden();
  }
}
