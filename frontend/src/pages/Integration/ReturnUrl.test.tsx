import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App } from '../../App';
import { resetSessionTransport } from '../../api/fetchClient';
import { SessionUser } from '../../context/AuthContext';
import { languageKey } from '../../i18n/language';
import { AdminReturnUrl, ReturnUrl, ReturnUrlSettings } from '../../models/returnUrl';

const shop = { id: '10000000-0000-0000-0000-000000000001', name: 'First shop' };
const merchantUser: SessionUser = { id: 'user-merchant', username: 'shop.user', roles: ['MERCHANT'], merchants: [shop] };
const adminUser: SessionUser = { id: 'user-admin', username: 'admin.one', roles: ['ADMIN'], merchants: [] };
const at = '2026-12-24T01:00:00Z';
const origin = 'http://127.0.0.1:28100';
const url = `${origin}/`;
const path = '/v1/merchant-integration/return-url';
const address = (state: ReturnUrl['state'], overrides: Partial<ReturnUrl> = {}): ReturnUrl =>
  ({ id: 'address-1', url, state, requestedBy: { userId: 'user-merchant', username: 'shop.user' }, requestedAt: at, reasonCode: null, ...overrides });
const settings = (overrides: Partial<ReturnUrlSettings> = {}): ReturnUrlSettings =>
  ({ enabled: true, allowedOrigins: [origin], approved: null, shown: false, open: null, refused: null, ...overrides });
const approved = (overrides: Partial<ReturnUrlSettings> = {}) => settings({ approved: address('APPROVED'), shown: true, ...overrides });

interface Request { method: string; path: string; headers: Headers; body: string }
type Answer = { status?: number; message?: string; code?: string; data?: unknown };
let requests: Request[];
/** Everything but the return address is answered here. Status 0 breaks the connection. */
function serve(answer: (request: Request) => Answer, user = merchantUser) {
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init: RequestInit = {}) => {
    const request = { method: init.method || 'GET', path: String(input), headers: new Headers(init.headers), body: String(init.body ?? '') };
    const data = (value: unknown) => new Response(JSON.stringify({ data: value }));
    if (request.path === '/v1/auth/csrf') return data({ token: 'csrf', headerName: 'X-CSRF-TOKEN' });
    if (request.path === '/v1/auth/me') return data(user);
    if (request.path.startsWith('/v1/events/outbox')) return data({ content: [], totalElements: 0, totalPages: 0 });
    if (request.path === '/v1/merchant-integration') return data({ enabled: true, operatorManaged: false, merchantId: shop.id, integrationId: null, keys: [] });
    if (request.path === '/v1/merchant-integration/callback') return data({ enabled: false, operatorManaged: false, allowedOrigins: [], active: null, latest: null, rotatableUrl: null, tests: [] });
    requests.push(request);
    const { status = 200, message, code, data: content } = answer(request);
    if (!status) throw new TypeError('Failed to fetch');
    return new Response(JSON.stringify(status < 400 ? { data: content } : { message, code }), { status });
  }));
}
const posts = () => requests.filter((request) => request.method === 'POST');
function open(place = '/integration') { window.history.replaceState({}, '', place); render(<App />); }
const button = (name: string) => screen.findByRole('button', { name });
const region = (name: string) => screen.findByRole('region', { name });

beforeEach(() => { requests = []; vi.stubGlobal('BroadcastChannel', undefined); });
afterEach(() => { cleanup(); resetSessionTransport(); vi.unstubAllGlobals(); vi.restoreAllMocks(); localStorage.clear(); sessionStorage.clear(); });

describe('the return address of a merchant', () => {
  it('is requested, approved, replaced and removed', async () => {
    let now = settings();
    serve((request) => {
      if (request.path === path && request.method === 'POST') now = settings({ ...now, open: address('REQUESTED', { id: 'next', url: JSON.parse(request.body).url }) });
      if (request.path === `${path}/next/withdraw`) now = { ...now, open: null };
      if (request.path === `${path}/address-1/remove`) now = settings();
      return { data: request.method === 'GET' ? now : now.open };
    });
    open();
    const input = await screen.findByLabelText('Page on your server');
    expect(screen.getByText(/It must start with http:\/\/127\.0\.0\.1:28100, followed by a path/)).toBeTruthy();
    expect((await button('Request this page')).hasAttribute('disabled')).toBe(true);
    fireEvent.change(input, { target: { value: ` ${url} ` } });
    fireEvent.click(await button('Request this page'));
    const requested = await region('Requested return address');
    expect(within(requested).getByText(/^An administrator has to approve this address first\.$/)).toBeTruthy();
    expect(posts()[0].body).toBe(JSON.stringify({ url }));
    expect(posts()[0].headers.get('X-Merchant-Id')).toBe(shop.id);
    expect(posts()[0].headers.get('X-CSRF-TOKEN')).toBe('csrf');
    expect(screen.queryByLabelText('Page on your server')).toBeNull();

    now = approved();
    fireEvent.click(await button('Refresh the return address'));
    expect(within(await region('Approved return address')).getByText('Approved')).toBeTruthy();
    expect(screen.queryByText(/no longer allows/)).toBeNull();
    fireEvent.change(await screen.findByLabelText('Another page on your server'), { target: { value: `${url}paid` } });
    fireEvent.click(await button('Request this page'));
    expect((await region('Requested return address')).textContent).toContain('Until then the button leads to the approved address.');
    fireEvent.click(await button('Withdraw the requested return address'));
    await waitFor(() => expect(screen.queryByRole('region', { name: 'Requested return address' })).toBeNull());

    fireEvent.click(await button('Remove the return address'));
    expect(screen.getByText(/Payers no longer get the button/)).toBeTruthy();
    fireEvent.click(await button('Keep'));
    expect(posts()).toHaveLength(3);
    fireEvent.click(await button('Remove the return address'));
    fireEvent.click(await button('Remove now'));
    expect(await screen.findByLabelText('Page on your server')).toBeTruthy();
    expect(screen.queryByRole('region', { name: 'Approved return address' })).toBeNull();
    expect(posts().map((request) => request.path)).toEqual([path, path, `${path}/next/withdraw`, `${path}/address-1/remove`]);
  });

  it.each([['REJECTED', 'WRONG_ADDRESS', 'Reason: The address looks wrong'], ['REVOKED', 'SECURITY_CONCERN', 'Reason: There is a security concern']] as const)(
    'says why it was %s', async (state, reasonCode, text) => {
      serve(() => ({ data: settings({ refused: address(state, { reasonCode }), open: address('REQUESTED', { id: 'next', url: `${url}next` }) }) }));
      open();
      expect(await region('Requested return address'), 'also beside a newer request').toBeTruthy();
      expect(within(await region('Decision of an administrator')).getByText(text)).toBeTruthy();
    });

  it('says when payers do not get the approved address', async () => {
    serve(() => ({ data: approved({ shown: false }) }));
    open();
    expect(within(await region('Approved return address')).getByText(/The operator no longer allows this address/)).toBeTruthy();
  });

  it('removes only the address that was shown when asked', async () => {
    let now = approved();
    serve((request) => request.method === 'POST' ? { status: 409, message: 'This address is no longer approved', code: 'RETURN_URL_NOT_APPROVED' } : { data: now });
    open();
    fireEvent.click(await button('Remove the return address'));
    now = approved({ approved: address('APPROVED', { id: 'address-2', url: `${url}new` }) });
    fireEvent.click(await button('Refresh the return address'));
    await screen.findByText(`${url}new`);
    expect(screen.queryByRole('button', { name: 'Remove now' }), 'the question was about the earlier one').toBeNull();
    now = approved();
    fireEvent.click(await button('Refresh the return address'));
    fireEvent.click(await button('Remove now'));
    expect((await screen.findByRole('alert')).textContent).toBe('This address is no longer approved');
    expect(posts().map((request) => request.path)).toEqual([`${path}/address-1/remove`]);
  });

  it('offers only removing while it is switched off', async () => {
    serve(() => ({ data: approved({ enabled: false, allowedOrigins: [], shown: false }) }));
    open();
    expect(await screen.findByText(/Return addresses are switched off/)).toBeTruthy();
    expect(await button('Remove the return address')).toBeTruthy();
    expect(screen.queryByLabelText(/page on your server/i)).toBeNull();
    expect(screen.queryByText(/no longer allows/)).toBeNull();
  });

  it('shows a refusal in both languages, and says when a result is unknown', async () => {
    localStorage.setItem(languageKey, 'zh-CN');
    let answer: Answer = { status: 400, message: 'url must be one of', code: 'RETURN_URL_NOT_ALLOWED' };
    serve((request) => request.method === 'POST' ? answer : { data: settings() });
    open();
    const input = await screen.findByLabelText('您服务器上的页面');
    fireEvent.change(input, { target: { value: 'http://shop.example/' } });
    fireEvent.click(await button('申请使用此页面'));
    expect((await screen.findByRole('alert')).textContent).toBe('不允许此地址。请使用列出的服务器地址，后面加上普通路径。');
    expect((input as HTMLInputElement).value, 'what was typed stays').toBe('http://shop.example/');
    fireEvent.change(screen.getByRole('combobox', { name: '语言' }), { target: { value: 'en' } });
    expect(screen.getByRole('alert').textContent).toBe('url must be one of');
    answer = { status: 0 };
    fireEvent.click(await button('Request this page'));
    expect(await screen.findByText(/could not confirm whether the request was sent/)).toBeTruthy();
  });
});

describe('the administrator page for return addresses', () => {
  const item = (state: ReturnUrl['state'], overrides: Partial<AdminReturnUrl> = {}): AdminReturnUrl =>
    ({ ...address(state), merchantId: shop.id, merchantName: shop.name, requesterInvitedBy: null, decidedBy: null, decidedAt: null, endedBy: null, endedAt: null, ...overrides });
  const list = (content: AdminReturnUrl[]) => ({ data: { content, totalElements: content.length, totalPages: 1, number: 0, size: 20, first: true, last: true, empty: !content.length } });

  it('approves, and then can revoke with a reason', async () => {
    let state: ReturnUrl['state'] = 'REQUESTED';
    serve((request) => {
      if (request.method === 'POST') state = request.path.endsWith('approve') ? 'APPROVED' : 'REVOKED';
      return request.method === 'POST' ? { data: item(state) } : list([item(state, { requesterInvitedBy: { userId: adminUser.id, username: adminUser.username } })]);
    }, adminUser);
    open('/events/outbox');
    fireEvent.click(await screen.findByRole('link', { name: 'Return addresses' }));
    fireEvent.click(await button(`Approve ${url} for First shop`));
    const confirm = screen.getByRole('group', { name: 'Confirm: Approve' });
    expect(within(confirm).getByText(/Payers of this merchant then see a button/)).toBeTruthy();
    expect(within(confirm).getByText(/You invited shop.user and saw the setup code/)).toBeTruthy();
    fireEvent.click(within(confirm).getByRole('button', { name: 'Approve now' }));
    fireEvent.click(await button(`Revoke ${url} for First shop`));
    const now = await button('Revoke now');
    expect(now.hasAttribute('disabled')).toBe(true);
    fireEvent.change(screen.getByLabelText('Reason'), { target: { value: 'WRONG_ADDRESS' } });
    fireEvent.click(now);
    await waitFor(() => expect(screen.queryAllByRole('button', { name: /for First shop/ })).toHaveLength(0));
    expect(posts().map((request) => [request.path, request.body])).toEqual([
      ['/v1/admin/return-urls/address-1/approve', ''], ['/v1/admin/return-urls/address-1/revoke', '{"reasonCode":"WRONG_ADDRESS"}']]);
    expect(screen.getByRole('region', { name: 'Return addresses table' })).toBeTruthy();
    expect(screen.getByText(/^1 return address ·/)).toBeTruthy();
  });

  it('closes a question about a request that has ended meanwhile', async () => {
    let state: ReturnUrl['state'] = 'REQUESTED';
    serve(() => list([item(state)]), adminUser);
    open('/admin/return-urls');
    fireEvent.click(await button(`Approve ${url} for First shop`));
    expect(screen.getByRole('group', { name: 'Confirm: Approve' })).toBeTruthy();
    state = 'WITHDRAWN';
    fireEvent.click(await button('Refresh'));
    await waitFor(() => expect(screen.queryByRole('button', { name: /for First shop/ })).toBeNull());
    expect(screen.queryByRole('group', { name: 'Confirm: Approve' })).toBeNull();
  });

  it('filters by its own states and is not offered to merchant users', async () => {
    serve(() => list([]), adminUser);
    open('/admin/return-urls?state=DISABLED');
    expect(await screen.findByText('No return addresses yet.')).toBeTruthy();
    fireEvent.change(screen.getByLabelText('Status'), { target: { value: 'REMOVED' } });
    expect(await screen.findByText('No return addresses have this status.')).toBeTruthy();
    expect(requests.map((request) => request.path)).toEqual(['/v1/admin/return-urls?page=0&size=20', '/v1/admin/return-urls?state=REMOVED&page=0&size=20']);
    cleanup(); resetSessionTransport(); requests = [];
    serve(() => list([]));
    open('/admin/return-urls');
    expect((await screen.findByRole('alert')).textContent).toBe('You do not have permission to view this page.');
    expect(screen.queryByRole('link', { name: 'Return addresses' })).toBeNull();
    expect(requests).toHaveLength(0);
  });
});
