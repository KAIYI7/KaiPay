import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App } from '../../App';
import { resetSessionTransport } from '../../api/fetchClient';
import { DEMO_POLLING_MS } from '../../config/demo';
import { languageKey } from '../../i18n/language';
import { Payment, PaymentStatus } from '../../models/payment';

const at = '2026-12-24T01:00:00Z';
const paymentId = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';
const strip = 'Demo · simulated payments · no real money';

/** The server's demo mode, as far as the pages need it. Any other request is a page asking for what the demo refuses. */
class DemoServer {
  shops = 0;
  /** The browser's session. A token is good only in the session that it was made for. */
  session: { token: string; signedIn: boolean } | null = null;
  sessions = 0;
  /** Keeps the answer to a start on its way */
  held: Promise<void> | null = null;
  /** Answers to paths that are out of order for a while */
  broken: Record<string, number> = {};
  status: PaymentStatus = 'CAPTURED';
  payments = [paymentId, 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'cccccccc-cccc-cccc-cccc-cccccccccccc'];
  usedUp = false;
  refusal: { status: number; code?: string; retryAfter?: string } | null = null;
  requests: { method: string; path: string; body: string }[] = [];
  unexpected: string[] = [];

  shop() { return { id: `shop-${this.shops}`, name: `Demo shop ${1000 + this.shops}`, customer: { id: `customer-${this.shops}`, name: 'Demo Customer' } }; }
  payment(): Payment {
    return { id: this.payments[this.shops - 1], merchantId: this.shop().id, customerId: this.shop().customer.id, amountCents: 5000, currency: 'MYR',
      status: this.status, idempotencyKey: 'key', metadata: {}, version: 1, createdAt: at, updatedAt: at };
  }
  end() { this.session = null; }
  answer(method: string, path: string, token: string | null): Response {
    const json = (data: unknown, status = 200, headers = {}) => new Response(JSON.stringify(status < 400 ? { data } : data), { status, headers });
    if (this.broken[path]) return json({ message: 'Out of order' }, this.broken[path]);
    const signedIn = !!this.session?.signedIn;
    if (path === '/v1/auth/csrf') {
      this.session ??= { token: `token-${++this.sessions}`, signedIn: false };
      return json({ token: this.session.token, headerName: 'X-CSRF-TOKEN' });
    }
    if (method === 'POST' && (!this.session || token !== this.session.token)) {
      return signedIn ? json({ message: 'Access denied', code: 'FORBIDDEN' }, 403) : json({ message: 'Authentication required', code: 'UNAUTHORIZED' }, 401);
    }
    if (method === 'POST' && path === '/v1/demo/start') {
      if (this.refusal) return json({ message: 'Refused', code: this.refusal.code }, this.refusal.status, this.refusal.retryAfter ? { 'Retry-After': this.refusal.retryAfter } : {});
      this.shops++; this.session = { token: `token-${++this.sessions}`, signedIn: true };
      return new Response(null, { status: 204 });
    }
    if (!signedIn) return json({ message: 'Authentication required', code: 'UNAUTHORIZED' }, 401);
    if (path === '/v1/auth/logout') { this.end(); return new Response(null, { status: 204 }); }
    if (path === '/v1/auth/me') return json({ id: `user-${this.shops}`, username: `demo-user-${this.shops}`, roles: ['MERCHANT'], merchants: [this.shop()] });
    if (path === '/v1/payments' && method === 'POST' && this.usedUp) return json({ message: 'Start over for a new one', code: 'DEMO_ACTIONS_USED_UP' }, 422);
    if (path === '/v1/payments' && method === 'POST') return json(this.payment(), 202);
    if (/^\/v1\/payments\/[0-9a-f-]{36}/.test(path) && !path.includes(this.payment().id)) return json({ message: 'Payment not found', code: 'PAYMENT_NOT_FOUND' }, 404);
    if (path === `/v1/payments/${this.payment().id}`) return json(this.payment());
    if (path === `/v1/payments/${this.payment().id}/refunds`) return method === 'POST'
      ? json({ id: 'refund', paymentId, merchantId: this.shop().id, amountCents: 5000, currency: 'MYR', status: 'COMPLETED', idempotencyKey: 'key', createdAt: at }, 201) : json([]);
    if (path === '/v1/ledger/balance') return json({ merchantId: this.shop().id, availableBalanceCents: 0, inTransitCents: 0, totalVolumeCents: 0, totalFeesCents: 0, totalRefundsCents: 0, currency: 'MYR' });
    if (/^\/v1\/payments(\?|$)/.test(path)) return json({ content: [this.payment()], totalElements: 1, totalPages: 1, last: true });
    if (/^\/v1\/ledger\/journals(\?|$)/.test(path)) return json({ content: [], totalElements: 0, totalPages: 0, last: true });
    this.unexpected.push(`${method} ${path}`);
    return json({ message: 'Not available in this demo', code: 'FORBIDDEN' }, 403);
  }
}
let server: DemoServer;

beforeEach(() => {
  server = new DemoServer();
  vi.stubEnv('VITE_PUBLIC_DEMO', 'true');
  vi.stubGlobal('BroadcastChannel', undefined);
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init: RequestInit = {}) => {
    const request = { method: init.method || 'GET', path: String(input), body: String(init.body ?? '') };
    server.requests.push(request);
    const answer = server.answer(request.method, request.path, new Headers(init.headers).get('X-CSRF-TOKEN'));
    if (request.path === '/v1/demo/start') await server.held;
    return answer;
  }));
  window.history.replaceState({}, '', '/');
});
afterEach(() => {
  cleanup(); resetSessionTransport(); vi.useRealTimers(); vi.unstubAllEnvs(); vi.unstubAllGlobals(); localStorage.clear();
  expect(server.unexpected).toEqual([]);
});
const button = (name: string | RegExp) => screen.getByRole('button', { name });
async function enter(path = '/') {
  render(<App />);
  fireEvent.click(await screen.findByRole('button', { name: 'Try the demo' }));
  await screen.findByRole('heading', { level: 1, name: /checkout/i });
  if (path !== '/') act(() => { window.history.pushState({}, '', path); window.dispatchEvent(new PopStateEvent('popstate')); });
}
const starts = () => server.requests.filter((request) => request.path === '/v1/demo/start');

describe('the start page', () => {
  it('says that nothing is real, asks for nothing and leads to a checkout that is ready to pay', async () => {
    window.history.replaceState({}, '', '/setup');
    render(<App />);
    expect(await screen.findByRole('heading', { name: 'Try KaiPay' })).toBeTruthy();
    expect(screen.getByText(strip)).toBeTruthy();
    expect(screen.getByText('This is a demo. No real money moves.')).toBeTruthy();
    expect(screen.getByText(/isn't connected to any other product with this name/)).toBeTruthy();
    expect(document.querySelector('input, textarea, form')).toBeNull();
    expect(document.querySelector('a')).toBeNull();

    fireEvent.click(button('Try the demo'));
    fireEvent.click(await screen.findByRole('button', { name: /^Pay RM/ }));
    await waitFor(() => expect(server.requests.some((request) => request.method === 'POST' && request.path === '/v1/payments')).toBe(true));
    expect(JSON.parse(server.requests.find((request) => request.path === '/v1/payments')!.body)).toMatchObject({ customerId: 'customer-1' });
    expect(starts()).toEqual([{ method: 'POST', path: '/v1/demo/start', body: '' }]);
    expect(window.location.pathname).toBe('/checkout-simulator');
  });
  it('is there in Simplified Chinese', async () => {
    localStorage.setItem(languageKey, 'zh-CN');
    render(<App />);
    expect(await screen.findByRole('button', { name: '试用演示' })).toBeTruthy();
    expect(screen.getByText('演示 · 模拟支付 · 没有真实资金')).toBeTruthy();
    expect(screen.getByText('这是演示。没有真实资金流动。')).toBeTruthy();
    expect(screen.getByText(/与其他同名产品没有任何关联/)).toBeTruthy();
  });
  it.each([
    [{ status: 429, code: 'DEMO_FULL', retryAfter: '61' }, 'All places in the demo are taken. Try again in about 2 min.'],
    [{ status: 429, code: 'DEMO_VISITOR_LIMIT', retryAfter: '3600' }, 'Too many demo shops were started from your network. Try again in about 60 min.'],
    // The proxy's own limit, and a server that is just starting
    [{ status: 429 }, 'KaiPay could not prepare a shop. Try again in a minute.'],
    [{ status: 502 }, 'KaiPay could not prepare a shop. Try again in a minute.'],
  ])('says why there is no place and when to try again: %j', async (refusal, text) => {
    server.refusal = refusal;
    render(<App />);
    fireEvent.click(await screen.findByRole('button', { name: 'Try the demo' }));
    expect((await screen.findByRole('alert')).textContent).toBe(text);
    server.refusal = null;
    fireEvent.click(button('Try the demo'));
    expect(await screen.findByRole('button', { name: /^Pay RM/ })).toBeTruthy();
  });
  it('offers no new shop while KaiPay cannot say whether the visitor still has one', async () => {
    server.shops = 1; server.session = { token: 'token', signedIn: true };
    server.broken['/v1/auth/csrf'] = 502;
    render(<App />);
    expect(await screen.findByText(/^KaiPay cannot be reached right now/)).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Try the demo' })).toBeNull();
    server.broken = {};
    fireEvent.click(button('Retry'));
    expect(await screen.findAllByText(/Demo shop 1001/)).toBeTruthy();
    expect(starts()).toEqual([]);
  });
  it('opens the shop later if only its first request failed', async () => {
    render(<App />);
    await screen.findByRole('button', { name: 'Try the demo' });
    server.broken['/v1/auth/me'] = 502;
    fireEvent.click(button('Try the demo'));
    expect(await screen.findByText(/^KaiPay cannot be reached right now/)).toBeTruthy();
    expect(screen.queryByRole('alert')).toBeNull();
    server.broken = {};
    fireEvent.click(button('Retry'));
    expect(await screen.findByRole('button', { name: /^Pay RM/ })).toBeTruthy();
    expect(starts()).toHaveLength(1);
  });
  it.each(['/', '/payments/a/b', '/dashboard/x', `/payments/${paymentId}`])('leads from %s to the checkout too', async (path) => {
    window.history.replaceState({}, '', path);
    render(<App />);
    fireEvent.click(await screen.findByRole('button', { name: 'Try the demo' }));
    expect(await screen.findByRole('button', { name: /^Pay RM/ })).toBeTruthy();
    expect(window.location.pathname).toBe('/checkout-simulator');
  });
  it('opens instead of the payer page, which the demo does not have', async () => {
    window.history.replaceState({}, '', '/pay');
    render(<App />);
    expect(await screen.findByRole('button', { name: 'Try the demo' })).toBeTruthy();
  });
});

describe('a sandbox', () => {
  it('shows the strip and only the pages that the demo has', async () => {
    await enter();
    expect(screen.getByText(strip)).toBeTruthy();
    expect(within(document.getElementById('workspace-navigation')!).getAllByRole('link').map((link) => link.getAttribute('href')))
      .toEqual(['/dashboard', '/payments', '/checkout-simulator', '/ledger']);
    expect(screen.queryByText(/demo-user/)).toBeNull();
    expect(screen.queryByRole('combobox', { name: 'Active merchant' })).toBeNull();
    // The payment comes before the options.
    expect(button(/^Pay RM/).compareDocumentPosition(screen.getByRole('radio', { name: /Authorize only/i }))
      & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  });
  it.each(['/sandbox', '/webhooks', '/integration', '/payouts', '/reconciliation', '/applications', '/admin/invitations', '/events/outbox', '/paymentsx'])(
    'leads from %s to the checkout', async (path) => {
      await enter(path);
      await waitFor(() => expect(window.location.pathname).toBe('/checkout-simulator'));
      expect(await screen.findByRole('button', { name: /^Pay RM/ })).toBeTruthy();
    });
  it.each(['/', '/dashboard', '/payments', '/ledger', `/payments/${paymentId}`])('has no link on %s to a page that the demo lacks', async (path) => {
    await enter(path);
    if (path === '/') { fireEvent.click(button(/^Pay RM/)); await screen.findByRole('link', { name: /^Manage this payment/ }); }
    else await waitFor(() => expect(screen.getAllByRole('heading', { level: 1 }).some((heading) => /checkout/i.test(heading.textContent!))).toBe(false));
    await waitFor(() => expect(document.querySelector('.animate-spin')).toBeNull());
    const links = Array.from(document.querySelectorAll('a[href]'), (link) => link.getAttribute('href')!).filter((href) => href !== '#main-content');
    expect(links.filter((href) => !/^\/(dashboard|payments|checkout-simulator|ledger)(\/|$)/.test(href))).toEqual([]);
  });
  it('refunds with a reason from a list, and lets nobody type a key', async () => {
    await enter(`/payments/${paymentId}`);
    fireEvent.click((await screen.findAllByRole('button', { name: /refund/i }))[0]);
    const dialog = within(await screen.findByRole('dialog'));
    expect(dialog.getAllByRole('textbox').map((field) => (field as HTMLInputElement).readOnly)).toEqual([true]);
    fireEvent.change(dialog.getByRole('combobox'), { target: { value: 'Order cancelled' } });
    fireEvent.submit(document.querySelector('form')!);
    await waitFor(() => expect(server.requests.some((request) => request.method === 'POST' && request.path.endsWith('/refunds'))).toBe(true));
    expect(JSON.parse(server.requests.find((request) => request.method === 'POST' && request.path.endsWith('/refunds'))!.body))
      .toEqual({ amountCents: 5000, reason: 'Order cancelled' });
  });
  it('takes nothing but an amount on the checkout, and no key for a capture', async () => {
    server.status = 'AUTHORIZED';
    await enter();
    const fields = screen.getAllByRole('textbox') as HTMLInputElement[];
    expect(fields).toHaveLength(1);
    fireEvent.change(fields[0], { target: { value: 'Somebody 12.50 real' } });
    expect(fields[0].value).toBe('12.50');
    act(() => { window.history.pushState({}, '', `/payments/${paymentId}`); window.dispatchEvent(new PopStateEvent('popstate')); });
    fireEvent.click((await screen.findAllByRole('button', { name: /capture/i }))[0]);
    expect(within(await screen.findByRole('dialog')).getAllByRole('textbox').map((field) => (field as HTMLInputElement).readOnly)).toEqual([true]);
  });
  it('says only that starting over helps when its actions are used up', async () => {
    await enter();
    server.usedUp = true;
    fireEvent.click(button(/^Pay RM/));
    expect(await screen.findByText('Start over for a new one')).toBeTruthy();
  });
  it('stops asking for a payment that never finishes, and still answers the Query button', async () => {
    server.status = 'PROCESSING';
    await enter();
    vi.useFakeTimers();
    act(() => { window.history.pushState({}, '', `/payments/${paymentId}`); window.dispatchEvent(new PopStateEvent('popstate')); });
    const reads = () => server.requests.filter((request) => request.path === `/v1/payments/${paymentId}`).length;
    await act(() => vi.advanceTimersByTimeAsync(10_000));
    expect(reads()).toBeGreaterThan(5);
    await act(() => vi.advanceTimersByTimeAsync(DEMO_POLLING_MS));
    const stopped = reads();
    expect(screen.getByText('Automatic updates stopped')).toBeTruthy();
    await act(() => vi.advanceTimersByTimeAsync(DEMO_POLLING_MS));
    expect(reads()).toBe(stopped);
    fireEvent.click(button(/^Query/));
    await act(() => vi.advanceTimersByTimeAsync(100));
    expect(reads()).toBe(stopped + 1);
    expect(screen.getByText(/payment and refunds re-read/)).toBeTruthy();
  });
  it('gives way to a new one, or stays if there is no place', async () => {
    await enter();
    expect(screen.getAllByText(/Demo shop 1001/)).toBeTruthy();
    act(() => { window.history.pushState({}, '', `/payments/${paymentId}`); window.dispatchEvent(new PopStateEvent('popstate')); });
    expect(await screen.findAllByText(new RegExp(paymentId))).toBeTruthy();
    server.refusal = { status: 429, code: 'DEMO_VISITOR_LIMIT', retryAfter: '600' };
    fireEvent.click(button('Start over'));
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Start over' }));
    expect((await within(screen.getByRole('dialog')).findByRole('alert')).textContent).toContain('Try again in about 10 min.');
    expect(window.location.pathname).toBe(`/payments/${paymentId}`);
    server.refusal = null;
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Start over' }));
    await waitFor(() => expect(window.location.pathname).toBe('/checkout-simulator'));
    expect(await screen.findAllByText(/Demo shop 1002/)).toBeTruthy();
    expect(screen.queryByText(/Demo shop 1001/)).toBeNull();
    expect(screen.queryByRole('dialog')).toBeNull();
    act(() => { window.history.pushState({}, '', '/payments'); window.dispatchEvent(new PopStateEvent('popstate')); });
    await waitFor(() => expect(document.querySelector(`a[href="/payments/${server.payments[1]}"]`)).toBeTruthy());
    expect(document.querySelector(`a[href="/payments/${paymentId}"]`)).toBeNull();
  });
  it('gives way to a new one even after its session has ended unnoticed', async () => {
    await enter();
    server.end();
    fireEvent.click(button('Start over'));
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Start over' }));
    expect(await screen.findAllByText(/Demo shop 1002/)).toBeTruthy();
  });
  it('ends when the visitor leaves, or by itself with an explanation', async () => {
    await enter();
    fireEvent.click(button('Leave'));
    fireEvent.click(await screen.findByRole('button', { name: 'Try the demo' }));
    await screen.findByRole('button', { name: /^Pay RM/ });
    server.end();
    fireEvent.click(button(/^Pay RM/));
    expect(await screen.findByText(/^Your demo shop has ended\./)).toBeTruthy();
    expect(button('Try the demo')).toBeTruthy();
  });
  it('is not closed by a page of the old one that asks for something in the meantime', async () => {
    await enter(`/payments/${paymentId}`);
    await screen.findByRole('button', { name: /^Query/ });
    let release = () => {};
    server.held = new Promise((resolve) => { release = resolve; });
    fireEvent.click(button('Start over'));
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Start over' }));
    await waitFor(() => expect(starts()).toHaveLength(2));
    // The old session has ended, and the browser doesn't have the new one yet.
    server.broken[`/v1/payments/${paymentId}`] = 401;
    const before = server.requests.length;
    fireEvent.click(button(/^Query/));
    await waitFor(() => expect(server.requests.length).toBeGreaterThan(before));
    await act(() => new Promise((resolve) => setTimeout(resolve, 20)));
    expect(screen.queryByText(/has ended/)).toBeNull();
    server.broken = {};
    release();
    expect(await screen.findAllByText(/Demo shop 1002/)).toBeTruthy();
    expect(screen.queryByText(/has ended/)).toBeNull();
  });
  it('tells the other tabs that it begins and that it is ready, also after a refusal', async () => {
    const said: unknown[] = [];
    vi.stubGlobal('BroadcastChannel', class { onmessage = null; postMessage(message: unknown) { said.push(message); } close() {} });
    server.refusal = { status: 429, code: 'DEMO_FULL' };
    render(<App />);
    fireEvent.click(await screen.findByRole('button', { name: 'Try the demo' }));
    await screen.findByRole('alert');
    expect(said).toEqual([{ phase: 'begin' }, { phase: 'complete' }]);
    server.refusal = null;
    fireEvent.click(button('Try the demo'));
    await screen.findByRole('button', { name: /^Pay RM/ });
    expect(said.slice(2)).toEqual([{ phase: 'begin' }, { phase: 'complete' }]);
  });
  it('ends in every tab, and a tab that never had one is not told about it', async () => {
    const tabs: { onmessage: ((event: { data: unknown }) => void) | null }[] = [];
    vi.stubGlobal('BroadcastChannel', class { onmessage = null; constructor() { tabs.push(this); } postMessage() {} close() {} });
    const elsewhere = async (change: () => void) => {
      act(() => tabs.at(-1)!.onmessage!({ data: { phase: 'begin' } }));
      expect(screen.queryByText(/Demo shop/)).toBeNull();
      change();
      await act(async () => tabs.at(-1)!.onmessage!({ data: { phase: 'complete' } }));
    };
    render(<App />);
    await screen.findByRole('button', { name: 'Try the demo' });
    await elsewhere(() => {});
    expect(await screen.findByRole('button', { name: 'Try the demo' })).toBeTruthy();
    expect(screen.queryByRole('status')).toBeNull();
    await elsewhere(() => { server.shops = 1; server.session = { token: 'other-tab', signedIn: true }; });
    expect(await screen.findAllByText(/Demo shop 1001/)).toBeTruthy();
    await elsewhere(() => server.end());
    expect(await screen.findByText(/^Your demo shop has ended\. That happens when you leave it/)).toBeTruthy();
  });
});

describe('the ordinary build', () => {
  it('has the sign-in page and nothing of the demo', async () => {
    vi.unstubAllEnvs();
    render(<App />);
    expect(await screen.findByRole('heading', { name: 'Sign in to KaiPay' })).toBeTruthy();
    expect(screen.queryByText(strip)).toBeNull();
    expect(screen.queryByRole('button', { name: 'Try the demo' })).toBeNull();
    expect(starts()).toEqual([]);
  });
});
