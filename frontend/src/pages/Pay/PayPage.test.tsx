import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { App } from '../../App';
import { CheckoutState, CheckoutView } from '../../api/checkoutApi';
import { languageKey } from '../../i18n/language';

const TOKEN = 'a'.repeat(43);
const OTHER = 'b'.repeat(43);
const view = (state: CheckoutState = 'READY', more: Partial<CheckoutView> = {}): CheckoutView => ({
  state, merchantName: 'Dinner Shop', amountCents: 4800, currency: 'MYR', reference: '27b7b67c', expiresAt: '2026-12-23T12:30:00Z',
  secondsLeft: 1450, changedAt: ['PROCESSING', 'APPROVED', 'DECLINED', 'FAILED'].includes(state) ? '2026-12-23T12:01:02Z' : null, returnUrl: null, ...more,
});
const ok = (data: CheckoutView) => new Response(JSON.stringify({ success: true, data }), { status: 200 });
const refused = (status: number, code: string, headers = {}) => new Response(JSON.stringify({ success: false, status, code }), { status, headers });

/** What the server answers next. The last answer of each list is repeated. */
type Answer = Response | Error | Promise<Response>;
let reads: Answer[];
let pays: Answer[];
const fetched = vi.fn();
const calls = (method: string) => fetched.mock.calls.filter(([, init]) => init.method === method).length;
let hidden = false;

const settle = (ms = 0) => act(async () => { await vi.advanceTimersByTimeAsync(ms); });
async function open(hash = `#${TOKEN}`) {
  window.history.replaceState(null, '', `/pay${hash}`);
  const shown = render(<App />);
  await settle();
  return shown;
}
const payButton = () => screen.queryByRole('button', { name: /^(Pay RM|支付)/ });
const usable = () => payButton()?.getAttribute('aria-disabled') === 'false';
const status = () => screen.getByRole('status').textContent;
async function pressPay() { fireEvent.click(payButton()!); await settle(); }
const later = () => { let answer!: (response: Response) => void; return { promise: new Promise<Response>((resolve) => { answer = resolve; }), answer: (response: Response) => answer(response) }; };

beforeEach(() => {
  vi.useFakeTimers();
  hidden = false;
  reads = [ok(view())];
  pays = [ok(view('PROCESSING'))];
  fetched.mockReset().mockImplementation(async (_path: string, init: RequestInit) => {
    const list = init.method === 'POST' ? pays : reads;
    const answer = await (list.length > 1 ? list.shift()! : list[0]);
    if (answer instanceof Error) throw answer;
    return answer.clone();
  });
  vi.stubGlobal('fetch', fetched);
  vi.spyOn(document, 'hidden', 'get').mockImplementation(() => hidden);
});
afterEach(() => {
  cleanup(); vi.useRealTimers(); vi.unstubAllGlobals(); vi.restoreAllMocks(); localStorage.clear();
  window.history.replaceState(null, '', '/');
});

describe('the payer page', () => {
  it('shows who gets how much, and pays with nothing but the link', async () => {
    const channel = vi.fn();
    vi.stubGlobal('BroadcastChannel', channel);
    await open();
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('Dinner Shop');
    expect(screen.getByText(/48\.00$/, { selector: 'p' })).toBeTruthy();
    expect(screen.getByText('27b7b67c')).toBeTruthy();
    expect(screen.getByText('Link valid for 24:10')).toBeTruthy();
    expect(screen.getByText(/SIMULATED CHECKOUT/)).toBeTruthy();
    expect(status()).toBe('No payment has arrived yet.');
    expect(document.title).toBe('Pay with KaiPay (simulated)');
    expect(document.querySelectorAll('input, textarea, form')).toHaveLength(0);
    expect(usable()).toBe(true);
    reads = [ok(view('APPROVED'))];
    await pressPay();
    expect(status()).toBe('Processing (simulated)…');
    expect(screen.queryByText(/Link valid/)).toBeNull();
    await settle(2000);
    expect(status()).toContain('Simulated payment approved.No real money moved.');
    expect(screen.getByText(/48\.00$/)).toBeTruthy();
    expect(screen.getByText('Dinner Shop')).toBeTruthy();
    expect(screen.getByText('KaiPay test instrument')).toBeTruthy();
    expect(document.querySelector('time')!.dateTime).toBe('2026-12-23T12:01:02Z');
    expect(document.activeElement).toBe(screen.getByRole('heading', { level: 1 }));
    expect(payButton()).toBeNull();
    await settle(120_000);
    expect(fetched.mock.calls.map(([path, init]) => [init.method, path])).toEqual([
      ['GET', '/v1/checkout'], ['POST', '/v1/checkout/pay'], ['GET', '/v1/checkout']]);
    for (const [, init] of fetched.mock.calls) {
      expect(init.headers).toEqual({ Authorization: `Bearer ${TOKEN}` });
      expect(init.credentials).toBe('omit');
      expect(init.body).toBeUndefined();
    }
    expect(channel, 'the sign-in code never starts').not.toHaveBeenCalled();
  });

  it.each([
    ['DECLINED', 'Simulated payment declined.Go back to the merchant.'],
    ['FAILED', 'Simulated payment failed.Go back to the merchant.'],
    ['EXPIRED', 'This link has expired.No payment has arrived. Go back to the merchant for a new one.'],
    ['CLOSED', "This merchant can't take payments now.No payment has arrived."],
    ['UNCLEAR', "KaiPay is not certain whether this was paid.Go back to the merchant and don't pay again until they have checked."],
    ['AMOUNT_CHANGED', 'The merchant changed this payment.Go back to the merchant.'],
  ] as const)('shows %s with amount and reference, and no Pay', async (state, text) => {
    reads = [ok(view(state, { secondsLeft: 0 }))];
    await open();
    expect(status()).toBe(text);
    expect(screen.getByText(/48\.00$/)).toBeTruthy();
    expect(screen.getByText('27b7b67c')).toBeTruthy();
    expect(payButton()).toBeNull();
    expect(screen.getByText('You can close this page and go back to the merchant.')).toBeTruthy();
    await settle(120_000);
    expect(calls('GET')).toBe(1);
  });

  it.each([['CHECKOUT_EXPIRED', 'This link has expired.'], ['CHECKOUT_CLOSED', "This merchant can't take payments now."],
    ['CHECKOUT_AMOUNT_CHANGED', 'The merchant changed this payment.'], ['CHECKOUT_UNCLEAR', 'KaiPay is not certain']])('takes %s as the answer to Pay', async (code, text) => {
    pays = [refused(409, code)];
    await open();
    await pressPay();
    expect(status()).toContain(text);
    await settle(120_000);
    expect(payButton()).toBeNull();
    expect(calls('GET')).toBe(1);
  });

  it('sends one Pay for many presses, and the button stays locked while it waits', async () => {
    const answer = later();
    pays = [answer.promise];
    await open();
    const button = payButton()!;
    button.focus();
    // Twice before the page is drawn again, then a few times more.
    act(() => { button.click(); button.click(); });
    for (let i = 0; i < 5; i++) fireEvent.click(button);
    await settle();
    expect(calls('POST')).toBe(1);
    const waiting = screen.getByRole('button', { name: 'Processing (simulated)…' });
    expect(waiting.getAttribute('aria-disabled')).toBe('true');
    expect(document.activeElement).toBe(waiting);
    // Coming back to the tab must not put Pay back while the answer is still on its way.
    act(() => { document.dispatchEvent(new Event('visibilitychange')); });
    await settle();
    expect(calls('GET')).toBe(1);
    answer.answer(ok(view('DECLINED')));
    await settle();
    expect(status()).toContain('declined');
  });

  it('ignores a status that was asked for before Pay', async () => {
    const early = later();
    reads = [ok(view()), early.promise, ok(view('PROCESSING'))];
    await open();
    act(() => { document.dispatchEvent(new Event('visibilitychange')); });
    expect(usable()).toBe(true);
    await pressPay();
    early.answer(ok(view()));
    await settle();
    expect(status()).toBe('Processing (simulated)…');
    expect(usable()).toBe(false);
  });

  it('asks for the status after a lost answer, and only then offers Pay again', async () => {
    pays = [new Error('connection lost')];
    const answer = later();
    reads = [ok(view()), new Error('still away'), answer.promise];
    await open();
    await pressPay();
    expect(status()).toBe("We don't know yet whether it went through. Checking…");
    expect(usable()).toBe(false);
    await settle(2000);
    expect(status()).toContain("We don't know yet");
    expect(usable()).toBe(false);
    answer.answer(ok(view()));
    await settle();
    expect(status()).toBe("No payment has arrived yet. You can press Pay again; you won't pay twice.");
    expect(usable()).toBe(true);
    pays = [refused(503, 'TEMPORARILY_UNAVAILABLE')];
    reads = [ok(view('APPROVED'))];
    await pressPay();
    expect(status(), 'it had arrived').toContain('approved');
  });

  it('does not say that no payment arrived while a press without an answer may still arrive', async () => {
    pays = [new Error('connection lost')];
    reads = [ok(view()), ok(view('EXPIRED')), ok(view('CLOSED')), ok(view('APPROVED'))];
    await open();
    await pressPay();
    expect(status()).toContain("We don't know yet");
    await settle(2000);
    expect(status()).toContain("We don't know yet");
    expect(usable()).toBe(false);
    await settle(2000);
    expect(status(), 'it arrived late').toContain('approved');
    cleanup();
    reads = [ok(view()), ok(view('EXPIRED'))];
    await open();
    await pressPay();
    await settle(28_000);
    expect(status()).toBe('This link has expired.If you already paid, the merchant has the result. Go back to the merchant.');
    const asked = calls('GET');
    await settle(60_000);
    expect(calls('GET')).toBe(asked);
  });

  it('gives up on an answer that never comes', async () => {
    fetched.mockImplementation((_path: string, init: RequestInit) => new Promise((_, reject) => {
      init.signal!.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')));
    }));
    await open();
    expect(status()).toBe('Checking this simulated payment…');
    await settle(15_000);
    expect(status()).toBe('KaiPay is busy. Trying again…');
    expect(payButton()).toBeNull();
  });

  it('waits as long as the server says, without offering Pay meanwhile', async () => {
    reads = [refused(429, 'RATE_LIMITED', { 'Retry-After': '20' }), ok(view())];
    pays = [refused(429, 'RATE_LIMITED', { 'Retry-After': '5' })];
    await open();
    expect(status()).toBe('KaiPay is busy. Trying again…');
    await settle(19_000);
    expect(calls('GET')).toBe(1);
    await settle(1000);
    expect(usable()).toBe(true);
    await pressPay();
    expect(status()).toBe('KaiPay is busy. Trying again…');
    expect(usable()).toBe(false);
    await settle(5000);
    expect(status(), 'it never reached a payment').toBe('No payment has arrived yet.');
    expect(usable()).toBe(true);
  });

  it('asks every 2 seconds for 30 seconds, then when the payer wants', async () => {
    await open();
    reads = [ok(view('PROCESSING'))];
    await pressPay();
    await settle(28_000);
    expect(calls('GET')).toBe(1 + 14);
    expect(status()).toBe('Still processing (simulated). You can go back; the merchant gets the result.');
    await settle(60_000);
    expect(calls('GET')).toBe(1 + 14);
    const answer = later();
    reads = [new Error('away for a moment'), answer.promise];
    const again = screen.getByRole('button', { name: 'Check again' });
    again.focus();
    fireEvent.click(again);
    await settle();
    expect(status()).toBe('KaiPay is busy. Trying again…');
    expect(screen.getByRole('button', { name: 'Processing (simulated)…' }), 'never Pay beside a payment').toBeTruthy();
    expect(document.activeElement).toBe(screen.getByRole('status'));
    answer.answer(ok(view('APPROVED')));
    await settle(2000);
    expect(status()).toContain('approved');
  });

  it('asks nothing while nobody looks, and at once when somebody does', async () => {
    await open();
    reads = [ok(view('PROCESSING'))];
    await pressPay();
    hidden = true;
    await settle(20_000);
    expect(calls('GET')).toBe(1);
    hidden = false;
    reads = [ok(view('APPROVED'))];
    act(() => { document.dispatchEvent(new Event('visibilitychange')); });
    await settle();
    expect(status()).toContain('approved');
    act(() => { document.dispatchEvent(new Event('visibilitychange')); });
    await settle();
    expect(calls('GET'), 'a final result needs no more questions').toBe(2);
  });
});

describe('the time left', () => {
  const spoken = () => document.querySelector('[aria-live=polite].sr-only')!.textContent;

  it('comes from the server, whatever the clock of this device says or does', async () => {
    vi.setSystemTime(new Date('2030-01-01T00:00:00Z'));
    await open();
    expect(screen.getByText('Link valid for 24:10')).toBeTruthy();
    vi.setSystemTime(new Date('2020-01-01T00:00:00Z'));
    await settle(10_000);
    expect(screen.getByText('Link valid for 24:00')).toBeTruthy();
  });
  it('is spoken at 5 minutes and at 1 minute', async () => {
    reads = [ok(view('READY', { secondsLeft: 302 }))];
    await open();
    expect(spoken()).toBe('');
    await settle(3000);
    expect(spoken()).toBe('This link is valid for less than 5 minutes.');
    await settle(240_000);
    expect(spoken()).toBe('This link is valid for less than 1 minute.');
    expect(calls('GET')).toBe(1);
  });
  it('at zero asks the server and shows its answer, such as a payment from another tab', async () => {
    reads = [ok(view('READY', { secondsLeft: 3 })), ok(view('APPROVED', { secondsLeft: 0 }))];
    await open();
    await settle(3000);
    expect(status()).toContain('approved');
    cleanup();
    reads = [ok(view('READY', { secondsLeft: 3 })), ok(view('EXPIRED', { secondsLeft: 0 }))];
    await open();
    payButton()!.focus();
    await settle(3000);
    expect(status()).toContain('expired');
    expect(document.activeElement).toBe(screen.getByRole('heading', { level: 1 }));
  });
});

describe('the link', () => {
  it.each(['', '#', '#short', `#${'a'.repeat(44)}`, `#${'a'.repeat(42)}%`])('%j is refused without asking the server', async (hash) => {
    await open(hash);
    expect(status()).toBe("This link doesn't work any more.");
    expect(fetched).not.toHaveBeenCalled();
  });
  it('that was replaced says so, also when Pay finds out', async () => {
    pays = [refused(404, 'CHECKOUT_NOT_FOUND')];
    await open();
    await pressPay();
    expect(status()).toBe("This link doesn't work any more.");
    expect(screen.getByText(/If you already paid, the merchant has the result/)).toBeTruthy();
    await settle(60_000);
    expect(calls('GET')).toBe(1);
  });
  it('can change in the same tab, and a late answer for the old one is ignored', async () => {
    const old = later();
    reads = [old.promise, ok(view('READY', { merchantName: 'Second Shop' }))];
    await open();
    window.history.replaceState(null, '', `/pay#${OTHER}`);
    act(() => { window.dispatchEvent(new HashChangeEvent('hashchange')); });
    await settle();
    expect(fetched.mock.lastCall![1].headers).toEqual({ Authorization: `Bearer ${OTHER}` });
    old.answer(ok(view('APPROVED')));
    await settle();
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('Second Shop');
    expect(usable()).toBe(true);
  });
  it('restored by the Back button offers Pay only after a fresh status', async () => {
    await open();
    expect(usable()).toBe(true);
    const fresh = later();
    reads = [fresh.promise];
    const restored = new Event('pageshow');
    Object.defineProperty(restored, 'persisted', { value: true });
    act(() => { window.dispatchEvent(restored); });
    expect(usable()).toBe(false);
    fresh.answer(ok(view('APPROVED')));
    await settle();
    expect(status()).toContain('approved');
    act(() => { window.dispatchEvent(new Event('pageshow')); });
    await settle();
    expect(calls('GET'), 'an ordinary load asks once').toBe(2);
  });
  it('restored while Pay was on its way remembers that no answer came', async () => {
    pays = [later().promise];
    reads = [ok(view()), ok(view('EXPIRED')), ok(view('PROCESSING'))];
    await open();
    await pressPay();
    const restored = new Event('pageshow');
    Object.defineProperty(restored, 'persisted', { value: true });
    act(() => { window.dispatchEvent(restored); });
    await settle();
    expect(status()).toContain("We don't know yet");
    await settle(2000);
    expect(status()).toBe('Processing (simulated)…');
  });
});

describe('the way back', () => {
  const returnUrl = 'http://127.0.0.1:28100/?reference=27b7b67c-0000-4000-8000-000000000000';
  const back = () => screen.queryByRole('link', { name: 'Back to Dinner Shop' });

  it('is there from the start, while Pay runs and beside the result', async () => {
    const answer = later();
    pays = [answer.promise];
    reads = [ok(view('READY', { returnUrl })), ok(view('APPROVED', { returnUrl }))];
    await open();
    expect(back()!.getAttribute('href')).toBe(returnUrl);
    expect(back()!.getAttribute('rel'), 'the address of this page stays here').toBe('noreferrer');
    expect(back()!.hasAttribute('target')).toBe(false);
    expect(payButton()!.compareDocumentPosition(back()!)).toBe(Node.DOCUMENT_POSITION_FOLLOWING);
    await pressPay();
    expect(back()).toBeTruthy();
    answer.answer(ok(view('PROCESSING', { returnUrl })));
    await settle();
    expect(back()).toBeTruthy();
    await settle(2000);
    expect(status()).toContain('approved');
    expect(back()!.getAttribute('href')).toBe(returnUrl);
    expect(screen.queryByText(/You can close this page/)).toBeNull();
    await settle(120_000);
    expect(window.location.pathname, 'nobody is sent away').toBe('/pay');
  });
  it.each(['EXPIRED', 'CLOSED', 'DECLINED', 'UNCLEAR'] as const)('is there when nothing can be paid (%s)', async (state) => {
    reads = [ok(view(state, { returnUrl }))];
    await open();
    expect(back()!.getAttribute('href')).toBe(returnUrl);
  });
  it('goes away with the next status once the address is no longer approved', async () => {
    reads = [ok(view('READY', { returnUrl })), ok(view('APPROVED'))];
    pays = [ok(view('PROCESSING', { returnUrl }))];
    await open();
    await pressPay();
    await settle(2000);
    expect(back()).toBeNull();
    expect(screen.getByText('You can close this page and go back to the merchant.')).toBeTruthy();
  });
  it('is missing without an approved address', async () => {
    await open();
    expect(screen.queryByRole('link')).toBeNull();
  });
});

it('speaks Chinese when chosen, with the same amount', async () => {
  localStorage.setItem(languageKey, 'zh-CN');
  reads = [ok(view('READY', { returnUrl: 'http://127.0.0.1:28100/?reference=1' }))];
  await open();
  expect(screen.getByRole('link', { name: '返回 Dinner Shop' })).toBeTruthy();
  expect(document.title).toBe('使用 KaiPay 支付（模拟）');
  expect(payButton()!.textContent).toMatch(/^支付 RM.48\.00 · 模拟$/);
  expect(status()).toBe('尚未收到任何支付。');
  fireEvent.change(screen.getByRole('combobox', { name: '语言' }), { target: { value: 'en' } });
  expect(status()).toBe('No payment has arrived yet.');
  expect(calls('GET')).toBe(1);
});
