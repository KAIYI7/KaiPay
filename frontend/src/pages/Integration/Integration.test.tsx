import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { QueryClient } from '@tanstack/react-query';
import { App } from '../../App';
import { resetSessionTransport } from '../../api/fetchClient';
import { SessionUser } from '../../context/AuthContext';
import { Integration, IntegrationKey } from '../../models/integration';

const shop = { id: '10000000-0000-0000-0000-000000000001', name: 'First shop' };
const second = { id: '10000000-0000-0000-0000-000000000002', name: 'Second shop' };
const merchantUser: SessionUser = { id: 'user-merchant', username: 'shop.user', roles: ['MERCHANT'], merchants: [shop, second] };
const integrationId = '20000000-0000-0000-0000-000000000001';
const at = '2026-12-23T01:00:00Z';
const credential = 'kp_int_m_00000000000000aa.' + 'S'.repeat(43);
const key = (keyId: string, overrides: Partial<IntegrationKey> = {}): IntegrationKey =>
  ({ keyId, createdBy: { userId: 'user-merchant', username: 'shop.user' }, createdAt: at, revokedAt: null, revokedBy: null, ...overrides });
const settings = (keys: IntegrationKey[], overrides: Partial<Integration> = {}): Integration =>
  ({ enabled: true, operatorManaged: false, merchantId: shop.id, integrationId: keys.length ? integrationId : null, keys, ...overrides });

interface Request { method: string; path: string; headers: Headers }
type Answer = { status?: number; message?: string; data?: unknown };
let requests: Request[];
const noCallback = { enabled: false, operatorManaged: false, allowedOrigins: [], active: null, latest: null, rotatableUrl: null, tests: [] };
/** Session routes and the callback settings are answered here, the key routes by answer. Status 0 breaks the connection. */
function serve(answer: (request: Request) => Answer | Promise<Answer>, user = merchantUser) {
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init: RequestInit = {}) => {
    const request = { method: init.method || 'GET', path: String(input), headers: new Headers(init.headers) };
    if (request.path === '/v1/auth/csrf') return new Response(JSON.stringify({ data: { token: 'csrf', headerName: 'X-CSRF-TOKEN' } }));
    if (request.path === '/v1/auth/me') return new Response(JSON.stringify({ data: user }));
    if (request.path === '/v1/merchant-integration/return-url') return new Response(JSON.stringify({ data: { enabled: false, allowedOrigins: [], approved: null, shown: false, open: null, refused: null } }));
    if (request.path === '/v1/merchant-integration/callback') return new Response(JSON.stringify({ data: noCallback }));
    requests.push(request);
    const { status = 200, message, data } = await answer(request);
    if (!status) throw new TypeError('Failed to fetch');
    return new Response(JSON.stringify(status < 400 ? { data } : { message }), { status });
  }));
}
const posts = () => requests.filter((request) => request.method === 'POST');
function open(path = '/integration') { window.history.replaceState({}, '', path); render(<App />); }
const table = () => screen.findByRole('region', { name: 'API keys table' });
const writeText = vi.fn<(text: string) => Promise<void>>();

beforeEach(() => {
  requests = [];
  vi.stubGlobal('BroadcastChannel', undefined);
  writeText.mockReset();
  Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true });
});
afterEach(() => {
  cleanup(); resetSessionTransport(); vi.unstubAllGlobals(); vi.restoreAllMocks();
  Reflect.deleteProperty(navigator, 'clipboard');
  localStorage.clear(); sessionStorage.clear();
});

describe('the integration page', () => {
  it('creates a key, shows its credential once, and keeps it out of every cache', async () => {
    const clients: QueryClient[] = [];
    const mount = QueryClient.prototype.mount;
    vi.spyOn(QueryClient.prototype, 'mount').mockImplementation(function (this: QueryClient) { clients.push(this); return mount.call(this); });
    const made = key('m_00000000000000aa');
    serve((request) => request.method === 'POST' ? { status: 201, data: { integrationId, key: made, credential } } :
      { data: settings(posts().length ? [made] : []) });
    open('/applications');
    fireEvent.click(await screen.findByRole('link', { name: 'Integration' }));
    expect(await screen.findByText('Made together with the first key.')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Create API key' }));

    expect(await screen.findByText(credential)).toBeTruthy();
    expect(document.activeElement?.textContent).toBe('Shown once. Copy it before you leave this window.');
    expect(posts()[0].path).toBe('/v1/merchant-integration/keys');
    expect(posts()[0].headers.get('X-Merchant-Id')).toBe(shop.id);
    expect(posts()[0].headers.get('X-CSRF-TOKEN')).toBe('csrf');
    expect(await screen.findByText(integrationId)).toBeTruthy();
    expect(screen.getByText(shop.id)).toBeTruthy();

    writeText.mockRejectedValueOnce(new Error('denied'));
    fireEvent.click(screen.getByRole('button', { name: 'Copy the credential' }));
    expect(await screen.findByText('Copying failed. Select the credential and copy it yourself.')).toBeTruthy();
    writeText.mockResolvedValueOnce();
    fireEvent.click(screen.getByRole('button', { name: 'Copy the credential' }));
    expect(await screen.findByText('Copied.')).toBeTruthy();
    expect(writeText).toHaveBeenLastCalledWith(credential);

    const cached = clients.flatMap((client) => [...client.getQueryCache().getAll().map((query) => query.state.data),
      ...client.getMutationCache().getAll().map((mutation) => mutation.state.data)]);
    expect(JSON.stringify([cached, { ...localStorage }, { ...sessionStorage }, window.location.href])).not.toContain('SSSS');
    fireEvent.click(screen.getByRole('button', { name: 'Done' }));
    expect(screen.queryByText(credential)).toBeNull();
  });

  it('forgets the credential when another merchant is selected', async () => {
    serve((request) => request.method === 'POST' ? { status: 201, data: { integrationId, key: key('m_00000000000000aa'), credential } } :
      { data: settings([]) });
    open();
    fireEvent.click(await screen.findByRole('button', { name: 'Create API key' }));
    await screen.findByText(credential);
    fireEvent.change(screen.getByLabelText(/merchant/i, { selector: 'select' }), { target: { value: second.id } });
    await waitFor(() => expect(requests[requests.length - 1].headers.get('X-Merchant-Id')).toBe(second.id));
    expect(screen.queryByText(credential)).toBeNull();
  });

  it('shows the credential when the focus came back while the key was being made', async () => {
    let finish!: (answer: Answer) => void;
    const made = key('m_00000000000000aa');
    serve((request) => request.method === 'POST' ? new Promise((resolve) => { finish = resolve; }) : { data: settings(posts().length ? [made] : []) });
    open();
    fireEvent.click(await screen.findByRole('button', { name: 'Create API key' }));
    await waitFor(() => expect(posts()).toHaveLength(1));
    const before = requests.length;
    fireEvent(window, new Event('focus'));
    await waitFor(() => expect(requests.length).toBeGreaterThan(before));
    finish({ status: 201, data: { integrationId, key: made, credential } });
    expect(await screen.findByText(credential)).toBeTruthy();
    fireEvent(window, new Event('focus'));
    await waitFor(() => expect(requests.length).toBeGreaterThan(before + 2));
    expect(screen.getByText(credential)).toBeTruthy();
    expect(posts()).toHaveLength(1);
  });

  it('asks before revoking and says who revoked a key', async () => {
    const old = key('m_00000000000000bb', { revokedAt: at, revokedBy: { userId: 'x', username: 'colleague' } });
    const byOperator = key('m_00000000000000cc', { revokedAt: at });
    const active = key('m_00000000000000aa');
    serve((request) => request.method === 'POST' ? { data: { ...active, revokedAt: at, revokedBy: active.createdBy } } :
      { data: settings([posts().length ? { ...active, revokedAt: at, revokedBy: active.createdBy } : active, old, byOperator]) });
    open();
    const region = await table();
    expect(within(region).getByText('by colleague')).toBeTruthy();
    expect(within(region).getByText('by an operator')).toBeTruthy();
    expect(within(region).getAllByRole('button')).toHaveLength(1);
    fireEvent.click(within(region).getByRole('button', { name: 'Revoke m_00000000000000aa' }));
    fireEvent.click(within(region).getByRole('button', { name: 'Keep' }));
    expect(posts()).toHaveLength(0);
    fireEvent.click(within(region).getByRole('button', { name: 'Revoke m_00000000000000aa' }));
    expect(within(region).getByText('Its server stops working at once.')).toBeTruthy();
    fireEvent.click(within(region).getByRole('button', { name: 'Revoke m_00000000000000aa now' }));
    await waitFor(() => expect(within(region).getAllByText('Revoked', { selector: 'td *' })).toHaveLength(3));
    expect(posts()[0].path).toBe('/v1/merchant-integration/keys/m_00000000000000aa/revoke');
    expect(posts()[0].headers.get('X-Merchant-Id')).toBe(shop.id);
    expect(within(region).queryAllByRole('button')).toHaveLength(0);
  });

  it('allows two active keys and no third', async () => {
    serve(() => ({ data: settings([key('m_00000000000000aa'), key('m_00000000000000bb')]) }));
    open();
    expect(await screen.findByText('Two keys are active. Revoke one to create another.')).toBeTruthy();
    expect(screen.getByRole('button', { name: 'Create API key' }).hasAttribute('disabled')).toBe(true);
  });

  it.each([
    ['switched off', { enabled: false }, /switched off in this KaiPay installation/],
    ['managed by an operator', { operatorManaged: true }, /An operator manages this merchant's integration/],
  ])('offers no new key when keys are %s, but still lets existing ones be revoked', async (_, overrides, text) => {
    serve(() => ({ data: settings([key('m_00000000000000aa')], overrides) }));
    open();
    expect(await screen.findByText(text)).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Create API key' })).toBeNull();
    expect(screen.getByRole('button', { name: 'Revoke m_00000000000000aa' })).toBeTruthy();
  });

  it('shows a refusal as it is and says when the result is unknown', async () => {
    let answer: Answer = { status: 409, message: 'There are already 2 active keys. Revoke one first' };
    serve((request) => request.method === 'POST' ? answer : { data: settings([]) });
    open();
    fireEvent.click(await screen.findByRole('button', { name: 'Create API key' }));
    expect((await screen.findByRole('alert')).textContent).toBe('There are already 2 active keys. Revoke one first');
    answer = { status: 0 };
    fireEvent.click(screen.getByRole('button', { name: 'Create API key' }));
    await waitFor(() => expect(screen.getByRole('alert').textContent).toMatch(/could not confirm whether the key was made/));
  });

  it.each([
    ['the credential', { status: 201, data: { integrationId, key: key('m_00000000000000aa'), credential } }, credential],
    ['that the result is unknown', { status: 0 }, /could not confirm whether the key was made/],
  ])('keeps showing %s when the list cannot be loaded again', async (_, answer: Answer, shown) => {
    serve((request) => request.method === 'POST' ? answer : posts().length ? { status: 503, message: 'down' } : { data: settings([]) });
    open();
    fireEvent.click(await screen.findByRole('button', { name: 'Create API key' }));
    expect(await screen.findByText(/this may be out of date/, undefined, { timeout: 5000 })).toBeTruthy();
    expect(screen.getByText(shown)).toBeTruthy();
    expect(screen.getByRole('button', { name: 'Refresh' })).toBeTruthy();
  });

  it('is not offered to administrators', async () => {
    serve(() => ({ data: { content: [], totalElements: 0, totalPages: 0, number: 0, size: 20, first: true, last: true, empty: true } }),
      { id: 'admin', username: 'admin', roles: ['ADMIN'], merchants: [] });
    open();
    expect((await screen.findByRole('alert')).textContent).toBe('You do not have permission to view this page.');
    expect(screen.queryByRole('link', { name: 'Integration' })).toBeNull();
    expect(requests).toHaveLength(0);
  });
});
