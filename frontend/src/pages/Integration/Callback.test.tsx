import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { QueryClient } from '@tanstack/react-query';
import { App } from '../../App';
import { resetSessionTransport } from '../../api/fetchClient';
import { SessionUser } from '../../context/AuthContext';
import { AdminCallback, Callback, CallbackSettings, CallbackTest } from '../../models/callback';

const shop = { id: '10000000-0000-0000-0000-000000000001', name: 'First shop' };
const merchantUser: SessionUser = { id: 'user-merchant', username: 'shop.user', roles: ['MERCHANT'], merchants: [shop] };
const adminUser: SessionUser = { id: 'user-admin', username: 'admin.one', roles: ['ADMIN'], merchants: [] };
const at = '2026-12-23T01:00:00Z';
const origin = 'http://127.0.0.1:9000';
const url = `${origin}/events`;
const path = '/v1/merchant-integration/callback';
const secret = 'S'.repeat(43);
const callback = (state: Callback['state'], overrides: Partial<Callback> = {}): Callback =>
  ({ id: 'callback-1', url, state, rotation: false, keyId: null, requestedBy: { userId: 'user-merchant', username: 'shop.user' }, requestedAt: at, reasonCode: null, ...overrides });
const settings = (overrides: Partial<CallbackSettings> = {}): CallbackSettings =>
  ({ enabled: true, operatorManaged: false, allowedOrigins: [origin], active: null, latest: null, rotatableUrl: null, tests: [], ...overrides });
const check = (result: string, overrides: Partial<CallbackTest> = {}): CallbackTest =>
  ({ eventId: `event-${result}`, keyId: 'key-1', startedAt: at, result, httpStatus: null, proven: false, ...overrides });

interface Request { method: string; path: string; headers: Headers; body: string }
type Answer = { status?: number; message?: string; data?: unknown };
let requests: Request[];
/** Session routes, the API keys and the return address are answered here, the callback routes by answer. Status 0 breaks the connection. */
function serve(answer: (request: Request) => Answer, user = merchantUser) {
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init: RequestInit = {}) => {
    const request = { method: init.method || 'GET', path: String(input), headers: new Headers(init.headers), body: String(init.body ?? '') };
    if (request.path === '/v1/auth/csrf') return new Response(JSON.stringify({ data: { token: 'csrf', headerName: 'X-CSRF-TOKEN' } }));
    if (request.path === '/v1/auth/me') return new Response(JSON.stringify({ data: user }));
    if (request.path.startsWith('/v1/events/outbox')) return new Response(JSON.stringify({ data: { content: [], totalElements: 0, totalPages: 0 } }));
    if (request.path === '/v1/merchant-integration') return new Response(JSON.stringify({ data: { enabled: true, operatorManaged: false, merchantId: shop.id, integrationId: null, keys: [] } }));
    if (request.path === '/v1/merchant-integration/return-url') return new Response(JSON.stringify({ data: { enabled: false, allowedOrigins: [], approved: null, shown: false, open: null, refused: null } }));
    requests.push(request);
    const { status = 200, message, data } = answer(request);
    if (!status) throw new TypeError('Failed to fetch');
    return new Response(JSON.stringify(status < 400 ? { data } : { message }), { status });
  }));
}
const posts = () => requests.filter((request) => request.method === 'POST');
function open(address = '/integration') { window.history.replaceState({}, '', address); render(<App />); }
const button = (name: string) => screen.findByRole('button', { name });

beforeEach(() => { requests = []; vi.stubGlobal('BroadcastChannel', undefined); });
afterEach(() => { cleanup(); resetSessionTransport(); vi.unstubAllGlobals(); vi.restoreAllMocks(); localStorage.clear(); sessionStorage.clear(); });

describe('the callback of a merchant', () => {
  it('goes from the request to an active callback and shows the secret only once', async () => {
    const clients: QueryClient[] = [];
    const mount = QueryClient.prototype.mount;
    vi.spyOn(QueryClient.prototype, 'mount').mockImplementation(function (this: QueryClient) { clients.push(this); return mount.call(this); });
    let now = settings();
    serve((request) => {
      if (request.method === 'GET') return { data: now };
      if (request.path === path) { now = settings({ latest: callback('REQUESTED') }); return { status: 201, data: now.latest }; }
      if (request.path === `${path}/secret`) {
        now = settings({ latest: callback('APPROVED', { keyId: 'key-1' }) });
        return { status: 201, data: { keyId: 'key-1', secret } };
      }
      const active = callback('ACTIVATED', { keyId: 'key-1' });
      const proven = check('ACCEPTED', { httpStatus: 200, proven: true });
      now = settings({ active, latest: active, rotatableUrl: url, tests: [proven] });
      return { data: { test: proven, activated: true } };
    });
    open();
    const input = await screen.findByLabelText('Address of your server');
    expect(screen.getByText(/It must start with http:\/\/127\.0\.0\.1:9000, followed by a path/)).toBeTruthy();
    expect((await button('Request approval')).hasAttribute('disabled')).toBe(true);
    fireEvent.change(input, { target: { value: ` ${url} ` } });
    fireEvent.click(await button('Request approval'));
    expect(await screen.findByText(/An administrator has to approve this address first/)).toBeTruthy();
    expect(posts()[0].body).toBe(JSON.stringify({ url }));
    expect(posts()[0].headers.get('X-Merchant-Id')).toBe(shop.id);
    expect(posts()[0].headers.get('X-CSRF-TOKEN')).toBe('csrf');
    expect(screen.queryByRole('button', { name: 'Create signing secret' })).toBeNull();
    expect(screen.queryByLabelText('Address of your server')).toBeNull();

    now = settings({ latest: callback('APPROVED') });
    fireEvent.click(await button('Refresh the callback'));
    const create = await button('Create signing secret');
    expect((await button('Test and activate')).hasAttribute('disabled')).toBe(true);
    fireEvent.click(create);
    expect(await screen.findByText(secret)).toBeTruthy();
    expect(document.activeElement?.textContent).toBe('Shown once. Copy it before you leave this window.');
    await waitFor(() => expect(screen.getByRole('button', { name: 'Test and activate' }).hasAttribute('disabled')).toBe(false));
    fireEvent.click(await button('Test and activate'));
    expect(await screen.findByText(/The callback is active/)).toBeTruthy();
    expect(posts().map((request) => request.path)).toEqual([path, `${path}/secret`, `${path}/activate`]);
    expect(screen.getByText(secret)).toBeTruthy();

    const cached = clients.flatMap((client) => [...client.getQueryCache().getAll().map((query) => query.state.data),
      ...client.getMutationCache().getAll().map((mutation) => mutation.state.data)]);
    expect(JSON.stringify([cached, { ...localStorage }, { ...sessionStorage }, window.location.href])).not.toContain('SSSS');
    fireEvent.click(await button('Done'));
    expect(screen.queryByText(secret)).toBeNull();
    const active = await screen.findByRole('region', { name: 'Active callback' });
    expect(within(active).getByText('key-1')).toBeTruthy();
    expect(within(active).getByRole('button', { name: 'Send a test' })).toBeTruthy();
  });

  it.each([
    [check('ACCEPTED', { httpStatus: 200 }), false, /without the right proof \(HTTP 200\)\. The callback was not activated\./],
    [check('IO_ERROR'), false, /could not connect to your server\. The callback was not activated\./],
    [check('HTTP_RETRYABLE', { httpStatus: 503 }), false, /refused the message \(HTTP 503\)/],
    [check('TIMEOUT'), false, /did not answer in time/],
    [check('ACCEPTED', { httpStatus: 200, proven: true }), false, /something changed during the test/],
  ])('explains why nothing was activated: %o', async (test, activated, text) => {
    serve((request) => ({ data: request.method === 'GET' ? settings({ latest: callback('APPROVED', { keyId: 'key-1' }) }) : { test, activated } }));
    open();
    fireEvent.click(await button('Test and activate'));
    expect((await screen.findByText(text)).getAttribute('role')).toBe('status');
    expect(screen.queryByText(/The callback is active/)).toBeNull();
  });

  it('asks before disabling, and keeps the old secret in use during a replacement', async () => {
    const active = callback('ACTIVATED', { keyId: 'key-1' });
    let now = settings({ active, latest: active, rotatableUrl: url });
    serve((request) => {
      if (request.path === `${path}/rotate`) now = settings({ active, latest: callback('APPROVED', { id: 'callback-2', rotation: true }) });
      if (request.path === `${path}/disable`) now = settings({ latest: callback('DISABLED'), rotatableUrl: url });
      return { data: request.method === 'GET' ? now : now.latest };
    });
    open();
    fireEvent.click(await button('Replace the signing secret'));
    expect(await screen.findByText(/The old signing secret stays in use until this one is activated/)).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Replace the signing secret' })).toBeNull();
    fireEvent.click(await button('Disable'));
    expect(screen.getByText(/KaiPay stops sending to this address/)).toBeTruthy();
    fireEvent.click(await button('Keep'));
    expect(posts()).toHaveLength(1);
    fireEvent.click(await button('Disable'));
    fireEvent.click(await button('Disable now'));
    expect(await button('Set it up again')).toBeTruthy();
    expect(posts().map((request) => request.path)).toEqual([`${path}/rotate`, `${path}/disable`]);
  });

  it('tests the active callback without activating anything', async () => {
    const active = callback('ACTIVATED', { keyId: 'key-1' });
    serve((request) => ({ data: request.method === 'GET' ? settings({ active, latest: active }) : { test: check('ACCEPTED', { httpStatus: 200, proven: true }), activated: false } }));
    open();
    fireEvent.click(await button('Send a test'));
    expect((await screen.findByText(/Your server proved that it has the secret \(HTTP 200\)\.$/)).getAttribute('role')).toBe('status');
    expect(posts().map((request) => request.path)).toEqual([`${path}/test`]);
  });

  it('takes the secret away when its request is withdrawn', async () => {
    let now = settings({ latest: callback('APPROVED') });
    serve((request) => {
      if (request.path.endsWith('/secret')) { now = settings({ latest: callback('APPROVED', { keyId: 'key-1' }) }); return { status: 201, data: { keyId: 'key-1', secret } }; }
      if (request.path.endsWith('/withdraw')) now = settings({ latest: callback('WITHDRAWN') });
      return { data: request.method === 'GET' ? now : now.latest };
    });
    open();
    fireEvent.click(await button('Create signing secret'));
    await screen.findByText(secret);
    fireEvent.click(await button('Withdraw'));
    expect(await screen.findByText('Withdrawn')).toBeTruthy();
    expect(screen.queryByText(secret)).toBeNull();
    expect(screen.getByLabelText('Address of your server')).toBeTruthy();
  });

  it('shows why an administrator ended a callback', async () => {
    serve(() => ({ data: settings({ latest: callback('REVOKED', { reasonCode: 'SECURITY_CONCERN' }) }) }));
    open();
    expect(await screen.findByText(/There is a security concern\. You can ask again below/)).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Set it up again' })).toBeNull();
  });

  it.each([['REJECTED', 'WRONG_ADDRESS', /The address looks wrong/], ['REVOKED', 'SECURITY_CONCERN', /There is a security concern/]] as const)(
    'shows that another request was %s while a callback stays active', async (state, reasonCode, text) => {
      serve(() => ({ data: settings({ active: callback('ACTIVATED', { keyId: 'key-1' }), latest: callback(state, { id: 'callback-2', url: `${url}2`, reasonCode }) }) }));
      open();
      const last = await screen.findByRole('region', { name: 'Last request' });
      expect(within(last).getByText(`${url}2`)).toBeTruthy();
      expect(within(last).getByText(text)).toBeTruthy();
      expect(screen.getByRole('region', { name: 'Active callback' })).toBeTruthy();
    });

  it('names the address that can be set up again, not the one that was rejected', async () => {
    serve(() => ({ data: settings({ latest: callback('REJECTED', { id: 'callback-2', url: `${url}2`, reasonCode: 'WRONG_ADDRESS' }), rotatableUrl: url }) }));
    open();
    expect((await screen.findByText(/needs no new approval/)).textContent).toBe(`The last active address, ${url}, needs no new approval.`);
    fireEvent.click(await button('Set it up again'));
    await waitFor(() => expect(posts().map((request) => request.path)).toEqual([`${path}/rotate`]));
  });

  it.each([[url, 'Another address'], [null, 'Address of your server']])('names the form after what can be asked for (%s)', async (rotatableUrl, label) => {
    const active = callback('ACTIVATED', { keyId: 'key-1' });
    serve(() => ({ data: settings({ active, latest: active, rotatableUrl }) }));
    open();
    expect(await screen.findByLabelText(label)).toBeTruthy();
  });

  it('takes the old secret away when the answer with the new one is lost', async () => {
    let answer: Answer = { status: 201, data: { keyId: 'key-1', secret } };
    serve((request) => request.method === 'POST' ? answer : { data: settings({ latest: callback('APPROVED', { keyId: posts().length ? 'key-1' : null }) }) });
    open();
    fireEvent.click(await button('Create signing secret'));
    await screen.findByText(secret);
    answer = { status: 0 };
    fireEvent.click(await button('Create the secret again'));
    expect(await screen.findByText(/Create it again: it was not shown/)).toBeTruthy();
    expect(screen.queryByText(secret)).toBeNull();
  });

  it('offers only switching off when callbacks are switched off', async () => {
    const active = callback('ACTIVATED', { keyId: 'key-1' });
    serve(() => ({ data: settings({ enabled: false, allowedOrigins: [], active, latest: active }) }));
    open();
    expect(await screen.findByText(/Callbacks are switched off/)).toBeTruthy();
    expect(screen.getByRole('button', { name: 'Disable' })).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Send a test' })).toBeNull();
    expect(screen.queryByLabelText(/^(Address of your server|Another address)$/)).toBeNull();
  });

  it('leaves a callback of the operator alone', async () => {
    serve(() => ({ data: settings({ operatorManaged: true }) }));
    open();
    expect(await screen.findByText(/An operator manages this merchant's callback/)).toBeTruthy();
    expect(screen.queryByLabelText(/^(Address of your server|Another address)$/)).toBeNull();
  });

  it('keeps the secret when the settings cannot be loaded again, and says when a result is unknown', async () => {
    let answer: Answer = { status: 201, data: { keyId: 'key-1', secret } };
    serve((request) => request.method === 'POST' ? answer : posts().length ? { status: 503, message: 'down' } : { data: settings({ latest: callback('APPROVED') }) });
    open();
    fireEvent.click(await button('Create signing secret'));
    expect(await screen.findByText(/this may be out of date/, undefined, { timeout: 5000 })).toBeTruthy();
    expect(screen.getByText(secret)).toBeTruthy();
    answer = { status: 0 };
    fireEvent.click(await button('Withdraw'));
    expect(await screen.findByText(/could not confirm whether the request was withdrawn/)).toBeTruthy();
    expect(screen.getByText(secret)).toBeTruthy();
    answer = { status: 409, message: 'There is no open callback request' };
    fireEvent.click(await button('Withdraw'));
    expect(await screen.findByText('There is no open callback request')).toBeTruthy();
  });
});

describe('the administrator page for callbacks', () => {
  const item = (state: Callback['state'], overrides: Partial<AdminCallback> = {}): AdminCallback => {
    const { keyId: _, ...base } = callback(state);
    return { ...base, merchantId: shop.id, merchantName: shop.name, requesterInvitedBy: null, decidedBy: null, decidedAt: null, endedBy: null, endedAt: null, ...overrides };
  };
  const list = (content: AdminCallback[]) => ({ data: { content, totalElements: content.length, totalPages: 1, number: 0, size: 20, first: true, last: true, empty: !content.length } });

  it('approves after a confirmation that names an own invitation', async () => {
    serve((request) => request.method === 'POST' ? { data: item('APPROVED') } :
      list([item(posts().length ? 'APPROVED' : 'REQUESTED', { requesterInvitedBy: { userId: adminUser.id, username: adminUser.username } })]), adminUser);
    open('/events/outbox');
    fireEvent.click(await screen.findByRole('link', { name: 'Merchant callbacks' }));
    fireEvent.click(await button(`Approve ${url} for First shop`));
    const confirm = screen.getByRole('group', { name: 'Confirm: Approve' });
    expect(within(confirm).getByText(/You invited shop.user and saw the setup code/)).toBeTruthy();
    expect(posts()).toHaveLength(0);
    fireEvent.click(within(confirm).getByRole('button', { name: 'Approve now' }));
    expect(await button(`Revoke ${url} for First shop`)).toBeTruthy();
    expect(posts()[0].path).toBe('/v1/admin/callbacks/callback-1/approve');
    expect(posts()[0].body).toBe('');
    expect(screen.queryByRole('group')).toBeNull();
  });

  it.each([['Reject', 'REQUESTED'], ['Revoke', 'ACTIVATED'], ['Revoke', 'DISABLED']] as const)('needs a reason to %s when it is %s', async (label, state) => {
    serve((request) => request.method === 'POST' ? { status: 409, message: 'The callback is already WITHDRAWN' } :
      list([item(state, { requesterInvitedBy: { userId: 'someone', username: 'admin.two' } })]), adminUser);
    open('/admin/callbacks');
    expect(await screen.findByText('invited by admin.two')).toBeTruthy();
    fireEvent.click(await button(`${label} ${url} for First shop`));
    const confirm = screen.getByRole('group', { name: `Confirm: ${label}` });
    expect(within(confirm).queryByText(/You invited/)).toBeNull();
    const now = within(confirm).getByRole('button', { name: `${label} now` });
    expect(now.hasAttribute('disabled')).toBe(true);
    fireEvent.change(within(confirm).getByLabelText('Reason'), { target: { value: 'WRONG_ADDRESS' } });
    fireEvent.click(now);
    expect((await screen.findByRole('alert')).textContent).toBe('The callback is already WITHDRAWN');
    expect(posts()[0].path).toBe(`/v1/admin/callbacks/callback-1/${label.toLowerCase()}`);
    expect(posts()[0].body).toBe('{"reasonCode":"WRONG_ADDRESS"}');
  });

  it('filters by status and offers nothing for a closed callback', async () => {
    serve(() => list([item('REPLACED', { decidedBy: { userId: 'x', username: 'admin.two' }, decidedAt: at, endedBy: { userId: 'y', username: 'shop.user' }, endedAt: at })]), adminUser);
    open('/admin/callbacks');
    const table = await screen.findByRole('region', { name: 'Callbacks table' });
    expect(within(table).queryAllByRole('button')).toHaveLength(0);
    expect(requests[0].path).toBe('/v1/admin/callbacks?page=0&size=20');
    fireEvent.change(screen.getByLabelText('Status'), { target: { value: 'REQUESTED' } });
    await waitFor(() => expect(requests[requests.length - 1].path).toBe('/v1/admin/callbacks?state=REQUESTED&page=0&size=20'));
  });

  it('is not offered to merchant users', async () => {
    serve(() => list([]));
    open('/admin/callbacks');
    expect((await screen.findByRole('alert')).textContent).toBe('You do not have permission to view this page.');
    expect(screen.queryByRole('link', { name: 'Merchant callbacks' })).toBeNull();
    expect(requests).toHaveLength(0);
  });
});
