import React from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { onlineManager, useMutation, useQuery, useQueryClient, QueryClient } from '@tanstack/react-query';
import { AuthProvider, SessionUser, useAuth } from './AuthContext';
import { MerchantProvider, useMerchant } from './MerchantContext';
import { LoginPage } from '../pages/Login/LoginPage';
import { PrincipalQueries } from '../App';
import { ApiError } from '../models/api';
import { apiRequest, resetSessionTransport, setCsrfToken, StaleSessionError } from '../api/fetchClient';
import { App } from '../App';

const sharedMerchant = { id: 'assigned-merchant', name: 'Assigned merchant' };
function user(username: string): SessionUser { return { id: username, username, roles: ['MERCHANT'], merchants: [sharedMerchant] }; }
function response(data: unknown, status = 200) {
  return status === 204 ? new Response(null, { status }) : new Response(JSON.stringify({ data, message: 'server error' }), { status });
}
const unavailable = () => new Response(JSON.stringify({ status: 503, code: 'TEMPORARILY_UNAVAILABLE', message: 'server error' }), { status: 503 });
interface Request { path: string; init: RequestInit; headers: Headers; resolve: (value: Response) => void; reject: (reason: Error) => void }
class Server {
  current: SessionUser | null = null;
  csrf = 'masked-anonymous';
  requests: Request[] = [];
  hold: (request: Request) => boolean = () => false;
  failLogout = false;
  constructor() {
    vi.stubGlobal('fetch', vi.fn((input: RequestInfo | URL, init: RequestInit) => new Promise<Response>((resolve, reject) => {
      const request = { path: String(input), init, headers: new Headers(init.headers), resolve, reject };
      this.requests.push(request);
      if (this.hold(request)) return;
      if (request.path === '/v1/auth/csrf') resolve(response({ token: this.csrf, headerName: 'X-CSRF-TOKEN' }));
      else if (request.path === '/v1/auth/me') resolve(this.current ? response(this.current) : response(null, 401));
      else if (request.path === '/v1/auth/login') {
        expect(request.headers.get('X-CSRF-TOKEN')).toBe(this.csrf);
        const credentials = new URLSearchParams(String(init.body));
        if (credentials.get('password') !== 'valid-password') { resolve(response(null, 401)); return; }
        this.current = user(credentials.get('username')!); this.csrf = 'masked-' + this.current.username;
        resolve(response(null, 204));
      } else if (request.path === '/v1/auth/logout') {
        expect(request.headers.get('X-CSRF-TOKEN')).toBe(this.csrf);
        if (this.failLogout) { resolve(response(null, 500)); return; }
        this.current = null; this.csrf = 'masked-after-logout'; resolve(response(null, 204));
      } else if (request.path === '/v1/private') resolve(response('private-' + this.current?.username));
      else if (request.path === '/v1/mutate') { expect(request.headers.get('X-CSRF-TOKEN')).toBe(this.csrf); resolve(response('mutation-' + this.current?.username)); }
      else if (request.path.startsWith('/v1/events') || request.path.startsWith('/v1/ledger/journals')) resolve(response({ content: [], totalElements: 0 }));
      else if (request.path.startsWith('/v1/payments') || request.path.startsWith('/v1/payouts')) resolve(response({ content: [], totalElements: 0 }));
      else if (request.path === '/v1/ledger/balance') resolve(response({ availableBalanceCents: 0, currency: 'MYR' }));
      else throw new Error('Unexpected route: ' + request.path);
    })));
  }
}
// Simulate two independent browser tabs connected to the same origin channel.
// The remote instance has no access to this tab's React context or transport.
class TabChannel {
  static instances: TabChannel[] = [];
  static messages: unknown[] = [];
  onmessage: ((event: MessageEvent<unknown>) => void) | null = null;
  closed = false;
  constructor(public name: string) { TabChannel.instances.push(this); }
  postMessage(data: unknown) {
    TabChannel.messages.push(data);
    for (const peer of TabChannel.instances) {
      if (peer !== this && peer.name === this.name && !peer.closed) peer.onmessage?.({ data } as MessageEvent<unknown>);
    }
  }
  close() { this.closed = true; }
}
const seenClients: QueryClient[] = [];
function PrivateView() {
  const { user, logout } = useAuth();
  const client = useQueryClient();
  if (!seenClients.includes(client)) seenClients.push(client);
  const { data } = useQuery({ queryKey: ['shared-merchant-private'], queryFn: () => apiRequest<string>('/v1/private') });
  const [result, setResult] = React.useState('');
  const mutation = useMutation({ mutationFn: () => apiRequest<string>('/v1/mutate', { method: 'POST' }), onSuccess: setResult });
  return <><p>Identity {user?.username}</p><p>{data}</p><p>{result}</p>
    <button onClick={() => void logout()}>Sign out</button>
    <button onClick={() => mutation.mutate()}>Mutate</button>
    <button onClick={() => void apiRequest('/v1/forbidden').catch(() => {})}>Forbidden</button></>;
}
function Harness() {
  const { user, initializing, revision } = useAuth();
  if (initializing) return <p>Initializing</p>;
  return user ? <PrincipalQueries key={revision}><PrivateView /></PrincipalQueries> : <LoginPage />;
}
function mount() { render(<AuthProvider><Harness /></AuthProvider>); }
async function login(username: string, password = 'valid-password') {
  await screen.findByText('Sign in to KaiPay');
  fireEvent.change(screen.getByLabelText('Username'), { target: { value: username } });
  fireEvent.change(screen.getByLabelText('Password'), { target: { value: password } });
  fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
}
beforeEach(() => { resetSessionTransport(); localStorage.clear(); seenClients.length = 0; TabChannel.instances = []; TabChannel.messages = []; vi.stubGlobal('BroadcastChannel', TabChannel); });
afterEach(() => { cleanup(); seenClients.forEach((client) => client.clear()); vi.unstubAllGlobals(); });

describe('session integration and principal cache lifetime', () => {
  it('bootstraps cookies, logs in with CSRF form, renews token and logs out with session token', async () => {
    const server = new Server(); mount(); await login('alice'); await screen.findByText('private-alice');
    fireEvent.click(screen.getByText('Mutate')); await screen.findByText('mutation-alice');
    fireEvent.click(screen.getByText('Sign out')); await screen.findByText('Sign in to KaiPay');
    await waitFor(() => expect(server.requests.filter((request) => request.path === '/v1/auth/csrf')).toHaveLength(4));
    const loginRequest = server.requests.find((request) => request.path === '/v1/auth/login')!;
    expect(loginRequest.headers.get('Content-Type')).toBe('application/x-www-form-urlencoded');
    expect(loginRequest.headers.has('X-Merchant-Id')).toBe(false);
    expect(server.requests.every((request) => request.init.credentials === 'same-origin' && request.init.cache === 'no-store')).toBe(true);
    expect(localStorage.length).toBe(0);
    expect(seenClients[0].getQueryCache().getAll()).toHaveLength(0);
  });
  it('rejects invalid credentials and clears the password field', async () => {
    const server = new Server(); mount(); await login('alice', 'wrong'); await screen.findByRole('alert');
    expect(server.current).toBeNull(); expect((screen.getByLabelText('Password') as HTMLInputElement).value).toBe('');
  });
  it('restores an existing session without replaying credentials', async () => {
    const server = new Server(); server.current = user('alice'); server.csrf = 'masked-alice'; mount();
    await screen.findByText('private-alice'); expect(server.requests.some((request) => request.path === '/v1/auth/login')).toBe(false);
  });
  it('expires a session on focus and makes a later authenticated request use a fresh cache', async () => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    server.current = null; fireEvent(window, new Event('focus')); await screen.findByText(/Your session expired/);
    expect(screen.queryByText('private-alice')).toBeNull(); await login('bob'); await screen.findByText('private-bob');
    expect(seenClients).toHaveLength(2); expect(seenClients[0]).not.toBe(seenClients[1]);
  });
  it.each([200, 401])('discards delayed old read status %s after another user logs in', async (status) => {
    const server = new Server(); server.current = user('alice'); server.hold = (request) => request.path === '/v1/private'; mount();
    await screen.findByText('Identity alice'); const old = server.requests.find((request) => request.path === '/v1/private')!;
    fireEvent.click(screen.getByText('Sign out')); await waitFor(() => expect((screen.getByRole('button', { name: 'Sign in' }) as HTMLButtonElement).disabled).toBe(false));
    server.hold = () => false; await login('bob'); await screen.findByText('private-bob');
    await act(async () => { old.resolve(response('private-alice', status)); });
    expect(screen.getByText('Identity bob')).toBeTruthy(); expect(screen.queryByText('private-alice')).toBeNull();
    expect(seenClients[1].getQueryData(['shared-merchant-private'])).toBe('private-bob');
  });
  it('discards old mutation completion after logout/login into the same merchant', async () => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    server.hold = (request) => request.path === '/v1/mutate'; fireEvent.click(screen.getByText('Mutate'));
    await waitFor(() => expect(server.requests.some((request) => request.path === '/v1/mutate')).toBe(true));
    const old = server.requests.find((request) => request.path === '/v1/mutate')!;
    fireEvent.click(screen.getByText('Sign out')); await waitFor(() => expect((screen.getByRole('button', { name: 'Sign in' }) as HTMLButtonElement).disabled).toBe(false));
    server.hold = () => false; await login('bob'); await screen.findByText('private-bob');
    await act(async () => { old.resolve(response('mutation-alice')); });
    expect(screen.queryByText('mutation-alice')).toBeNull(); expect(seenClients[0].getQueryCache().getAll()).toHaveLength(0);
  });
  it('serializes a delayed logout before the next login and refreshes the token', async () => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    server.hold = (request) => request.path === '/v1/auth/logout'; fireEvent.click(screen.getByText('Sign out'));
    await screen.findByText('Sign in to KaiPay'); const button = screen.getByRole('button', { name: 'Sign in' }) as HTMLButtonElement;
    expect(button.disabled).toBe(true); fireEvent.click(button);
    expect(server.requests.some((request) => request.path === '/v1/auth/login')).toBe(false);
    const old = server.requests.find((request) => request.path === '/v1/auth/logout')!;
    server.current = null; server.csrf = 'masked-after-delayed-logout';
    await act(async () => { old.resolve(response(null, 204)); }); await waitFor(() => expect(button.disabled).toBe(false));
    await login('bob'); await screen.findByText('private-bob');
  });
  it('reports uncertainty on failed server logout while clearing private client views', async () => {
    const server = new Server(); server.current = user('alice'); server.failLogout = true; mount(); await screen.findByText('private-alice');
    fireEvent.click(screen.getByText('Sign out')); await screen.findByText(/Unable to confirm server logout/);
    expect(server.current?.username).toBe('alice'); expect(screen.queryByText('private-alice')).toBeNull();
  });
  it('keeps forbidden distinct from unauthenticated and does not log out on 403', async () => {
    const server = new Server(); server.current = user('alice'); server.hold = (request) => request.path === '/v1/forbidden'; mount(); await screen.findByText('private-alice');
    const result = apiRequest('/v1/forbidden').catch((error: ApiError) => error);
    server.requests.find((request) => request.path === '/v1/forbidden')!.resolve(response(null, 403));
    expect((await result as ApiError).status).toBe(403); expect(screen.getByText('Identity alice')).toBeTruthy();
    const expired = apiRequest('/v1/forbidden').catch((error: ApiError) => error);
    server.requests.filter((request) => request.path === '/v1/forbidden')[1].resolve(response(null, 401));
    expect((await expired as ApiError).status).toBe(401); await screen.findByText(/Your session expired/);
  });
  it('blocks mutations before CSRF bootstrap and suppresses stale transport results', async () => {
    const server = new Server(); await expect(apiRequest('/v1/mutate', { method: 'POST' })).rejects.toThrow('Refresh the session');
    expect(server.requests).toHaveLength(0); setCsrfToken({ token: 'masked-anonymous', headerName: 'X-CSRF-TOKEN' });
    server.hold = () => true; const pending = apiRequest('/v1/mutate', { method: 'POST' }); resetSessionTransport();
    server.requests[0].resolve(response('old-result')); await expect(pending).rejects.toBeInstanceOf(StaleSessionError);
  });
  it('uses only server memberships despite forged localStorage and renders no merchant operations calls', async () => {
    const server = new Server(); server.current = user('alice'); localStorage.setItem('kaipay_active_merchant_id', 'forged-merchant');
    window.history.replaceState({}, '', '/dashboard'); render(<App />); await screen.findAllByText('Assigned merchant');
    await waitFor(() => expect(server.requests.some((request) => request.path.startsWith('/v1/payments'))).toBe(true));
    expect(server.requests.filter((request) => !request.path.startsWith('/v1/auth')).every((request) => request.headers.get('X-Merchant-Id') === sharedMerchant.id)).toBe(true);
    expect(server.requests.some((request) => request.path.startsWith('/v1/events'))).toBe(false);
    expect(screen.queryByText('DLT Explorer')).toBeNull(); expect(screen.queryByText('Outbox Stream')).toBeNull();
  });
  it('denies unassigned membership selection in context', () => {
    function Switch() {
      const { setActiveMerchant, activeMerchant } = useMerchant();
      return <button onClick={() => {
        expect(() => setActiveMerchant({ id: 'forged', name: 'Forged' })).toThrow('not an assigned membership');
      }}>{activeMerchant.name}</button>;
    }
    render(<MerchantProvider memberships={[sharedMerchant]}><Switch /></MerchantProvider>);
    fireEvent.click(screen.getByText('Assigned merchant')); expect(screen.queryByText('Forged')).toBeNull();
  });
  it('renders admin global ledger without a merchant header or implicit balance requests', async () => {
    const server = new Server(); server.current = { id: 'admin', username: 'operator', roles: ['ADMIN'], merchants: [] };
    window.history.replaceState({}, '', '/ledger'); render(<App />); await screen.findByText('operator');
    await waitFor(() => expect(server.requests.some((request) => request.path.startsWith('/v1/ledger/journals'))).toBe(true));
    expect(server.requests.every((request) => !request.headers.has('X-Merchant-Id'))).toBe(true);
    expect(server.requests.some((request) => request.path === '/v1/ledger/balance')).toBe(false);
    expect(screen.queryByText('Payments')).toBeNull(); expect(screen.getByText('DLT Explorer')).toBeTruthy();
  });
  it('routes each role to its own payouts page', async () => {
    const server = new Server(); server.current = { id: 'admin', username: 'operator', roles: ['ADMIN'], merchants: [] };
    window.history.replaceState({}, '', '/admin/payouts'); render(<App />);
    expect((await screen.findByRole('link', { name: 'Payouts' })).getAttribute('href')).toBe('/admin/payouts');
    expect(await screen.findByLabelText('Merchant UUID')).toBeTruthy();
    expect(server.requests.some((request) => request.path.includes('/payouts'))).toBe(false);
    cleanup(); resetSessionTransport(); server.current = user('alice');
    window.history.replaceState({}, '', '/payouts'); render(<App />);
    expect((await screen.findByRole('link', { name: 'Payouts' })).getAttribute('href')).toBe('/payouts');
    await waitFor(() => expect(server.requests.some((request) => request.path.startsWith('/v1/payouts?'))).toBe(true));
    expect(server.requests.some((request) => request.path.startsWith('/v1/admin/payouts'))).toBe(false);
  });
  it('denies direct merchant navigation for admin before any merchant API request', async () => {
    const server = new Server(); server.current = { id: 'admin', username: 'operator', roles: ['ADMIN'], merchants: [] };
    window.history.replaceState({}, '', '/payments/guessed-id'); render(<App />); await screen.findByRole('alert');
    expect(server.requests.every((request) => request.path.startsWith('/v1/auth'))).toBe(true);
  });

  it('broadcasts only non-secret begin/complete notifications for login/logout', async () => {
    const server = new Server(); mount(); await login('alice'); await screen.findByText('private-alice');
    fireEvent.click(screen.getByText('Sign out'));
    await waitFor(() => expect(TabChannel.messages).toEqual([{ phase: 'begin' }, { phase: 'complete' }, { phase: 'begin' }, { phase: 'complete' }]));
    expect(JSON.stringify(TabChannel.messages)).not.toContain('alice');
    expect(server.current).toBeNull();
  });
  it('invalidates the other tab on transition begin, restores B on completion and ignores old 401', async () => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    server.hold = (request) => request.path === '/v1/private';
    const staleRead = apiRequest('/v1/private').catch((error: Error) => error);
    const old = server.requests.filter((request) => request.path === '/v1/private')[1];
    const remote = new TabChannel('kaipay-auth-transition');
    act(() => remote.postMessage({ phase: 'begin' }));
    expect(screen.queryByText('Identity alice')).toBeNull(); expect(screen.queryByText('private-alice')).toBeNull();
    expect(seenClients[0].getQueryCache().getAll()).toHaveLength(0);
    expect((screen.getByRole('button', { name: 'Sign in' }) as HTMLButtonElement).disabled).toBe(true);
    // The receiving tab does not rebroadcast, avoiding notification loops.
    expect(TabChannel.messages).toEqual([{ phase: 'begin' }]);
    server.current = user('bob'); server.csrf = 'masked-bob'; server.hold = () => false;
    act(() => remote.postMessage({ phase: 'complete' })); await screen.findByText('private-bob');
    await act(async () => old.resolve(response(null, 401)));
    expect(await staleRead).toBeInstanceOf(StaleSessionError);
    expect(screen.getByText('Identity bob')).toBeTruthy(); expect(screen.queryByText('Identity alice')).toBeNull();
    expect(TabChannel.messages).toEqual([{ phase: 'begin' }, { phase: 'complete' }]);
    fireEvent.click(screen.getByText('Mutate')); await screen.findByText('mutation-bob');
    expect(server.requests.find((request) => request.path === '/v1/mutate')!.headers.get('X-CSRF-TOKEN')).toBe('masked-bob');
  });
  const meRequests = (server: Server) => server.requests.filter((request) => request.path === '/v1/auth/me');
  it('sends the click that brings the focus back, once, and keeps the page', async () => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    const button = screen.getByText('Mutate');
    fireEvent(window, new Event('focus')); fireEvent.click(button);
    await screen.findByText('mutation-alice');
    await waitFor(() => expect(server.requests.filter((request) => request.path === '/v1/private')).toHaveLength(2));
    expect(screen.getByText('Mutate')).toBe(button); expect(screen.getByText('mutation-alice')).toBeTruthy();
    expect(server.requests.filter((request) => request.path === '/v1/mutate')).toHaveLength(1);
  });
  it('clears A once a focus check finds B, and never gives the page of A the token of B', async () => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    server.current = user('bob'); server.csrf = 'masked-bob';
    server.hold = (request) => ['/v1/auth/me', '/v1/mutate'].includes(request.path);
    fireEvent(window, new Event('focus')); await waitFor(() => expect(meRequests(server)).toHaveLength(2));
    expect(screen.getByText('private-alice')).toBeTruthy();
    fireEvent.click(screen.getByText('Mutate'));
    await waitFor(() => expect(server.requests.some((request) => request.path === '/v1/mutate')).toBe(true));
    expect(server.requests.find((request) => request.path === '/v1/mutate')!.headers.get('X-CSRF-TOKEN')).toBe('masked-anonymous');
    await act(async () => meRequests(server)[1].resolve(response(user('bob'))));
    expect(screen.queryByText('Identity alice')).toBeNull(); expect(screen.queryByText('private-alice')).toBeNull();
    expect(seenClients[0].getQueryCache().getAll()).toHaveLength(0);
    server.hold = () => false; await waitFor(() => expect(meRequests(server)).toHaveLength(3));
    await act(async () => meRequests(server)[2].resolve(response(user('bob')))); await screen.findByText('private-bob');
    expect(seenClients).toHaveLength(2);
  });
  it.each<[string, Partial<SessionUser>]>([['merchants', { merchants: [] }], ['role', { roles: ['ADMIN'] }]])('rebuilds the page when the same user has other %s', async (_what, change) => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    server.current = { ...user('alice'), ...change }; fireEvent(window, new Event('focus'));
    await waitFor(() => expect(seenClients).toHaveLength(2)); await screen.findByText('private-alice');
  });
  it.each(['/v1/auth/csrf', '/v1/auth/me'])('hides A when a focus check takes too long at %s', async (slow) => {
    const limit = new AbortController(); const timeout = vi.spyOn(AbortSignal, 'timeout').mockReturnValue(limit.signal);
    try {
      const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
      server.hold = (request) => { request.init.signal!.addEventListener('abort', () => request.reject(new DOMException('Aborted', 'AbortError'))); return request.path === slow; };
      fireEvent(window, new Event('focus')); await waitFor(() => expect(server.requests.filter((request) => request.path === slow)).toHaveLength(2));
      expect(timeout).toHaveBeenCalledWith(5000); expect(screen.getByText('private-alice')).toBeTruthy();
      await act(async () => limit.abort());
      expect(screen.queryByText('private-alice')).toBeNull(); expect(screen.queryByText('Identity alice')).toBeNull();
    } finally { timeout.mockRestore(); }
  });
  it('reads the token before the user, so that it cannot belong to the next user', async () => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    const tokens = () => server.requests.filter((request) => request.path === '/v1/auth/csrf');
    server.hold = (request) => request.path === '/v1/auth/csrf';
    fireEvent(window, new Event('focus')); await waitFor(() => expect(tokens()).toHaveLength(2));
    expect(meRequests(server)).toHaveLength(1);
    await act(async () => tokens()[1].resolve(response({ token: 'masked-anonymous', headerName: 'X-CSRF-TOKEN' })));
    expect(meRequests(server)).toHaveLength(2);
  });
  it('stays signed out when the click that brings the focus back is on Sign out', async () => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    server.hold = (request) => request.path === '/v1/auth/me';
    fireEvent(window, new Event('focus')); await waitFor(() => expect(meRequests(server)).toHaveLength(2));
    fireEvent.click(screen.getByText('Sign out')); await screen.findByText('Sign in to KaiPay');
    await act(async () => meRequests(server)[1].resolve(response(user('alice'))));
    expect(screen.queryByText('Identity alice')).toBeNull(); expect(screen.getByText('Sign in to KaiPay')).toBeTruthy();
  });
  it.each([['focus first', true], ['focus last', false]])('rebuilds once when a tab becomes visible and focused, %s', async (_order, focusFirst) => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    if (focusFirst) fireEvent(window, new Event('focus'));
    fireEvent(document, new Event('visibilitychange'));
    if (!focusFirst) fireEvent(window, new Event('focus'));
    expect(screen.queryByText('private-alice')).toBeNull(); await screen.findByText('private-alice');
    expect(seenClients).toHaveLength(2);
    fireEvent.click(screen.getByText('Mutate')); await screen.findByText('mutation-alice');
  });
  it('ignores an older focus check after a newer one found B', async () => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    server.hold = (request) => request.path === '/v1/auth/me';
    fireEvent(window, new Event('focus')); await waitFor(() => expect(meRequests(server)).toHaveLength(2));
    fireEvent(window, new Event('focus')); await waitFor(() => expect(meRequests(server)).toHaveLength(3));
    server.current = user('bob'); server.hold = () => false;
    await act(async () => meRequests(server)[2].resolve(response(user('bob')))); await screen.findByText('private-bob');
    await act(async () => meRequests(server)[1].resolve(response(user('alice'))));
    expect(screen.queryByText('Identity alice')).toBeNull(); expect(screen.getByText('private-bob')).toBeTruthy();
  });
  it('hides A immediately while the check of a tab that was hidden awaits a delayed B response', async () => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    server.current = user('bob'); server.csrf = 'masked-bob'; server.hold = (request) => request.path === '/v1/auth/me';
    fireEvent(document, new Event('visibilitychange'));
    expect(screen.queryByText('private-alice')).toBeNull(); expect(screen.queryByText('Identity alice')).toBeNull();
    expect(seenClients[0].getQueryCache().getAll()).toHaveLength(0);
    await waitFor(() => expect(server.requests.filter((request) => request.path === '/v1/auth/me')).toHaveLength(2));
    const check = server.requests.filter((request) => request.path === '/v1/auth/me')[1];
    await act(async () => check.resolve(response(user('bob')))); await screen.findByText('private-bob');
    expect(seenClients[1]).not.toBe(seenClients[0]);
  });
  it.each([['focus', window], ['visibilitychange', document]] as const)('leaves private data cleared if the check on %s fails over the network', async (event, target) => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    server.hold = (request) => { if (request.path !== '/v1/auth/me') return false; request.reject(new TypeError('connection failed')); return true; };
    fireEvent(target, new Event(event));
    await screen.findByText(/Unable to verify session/); expect(screen.queryByText('private-alice')).toBeNull();
    expect(seenClients[0].getQueryCache().getAll()).toHaveLength(0);
  });
  it.each(['/v1/auth/csrf', '/v1/auth/me'])('says that KaiPay is unavailable, not that anyone was signed out, if %s cannot look the session up', async (path) => {
    const server = new Server(); server.current = user('alice');
    server.hold = (request) => { if (request.path !== path) return false; request.resolve(unavailable()); return true; };
    mount(); await screen.findByRole('heading', { name: 'KaiPay is temporarily unavailable' });
    expect(screen.queryByText('Sign in to KaiPay')).toBeNull(); expect(screen.queryByLabelText('Password')).toBeNull();
    server.hold = () => false; fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    await screen.findByText('private-alice');
    expect(server.requests.some((request) => request.path === '/v1/auth/login')).toBe(false);
  });
  it('hides private data when KaiPay becomes unavailable, and shows the plain sign-in form if nobody is signed in afterwards', async () => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    server.hold = (request) => { request.resolve(unavailable()); return true; };
    fireEvent(document, new Event('visibilitychange'));
    await screen.findByText(/session cannot be checked right now/); expect(screen.queryByText('private-alice')).toBeNull();
    server.hold = () => false; server.current = null; fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    await screen.findByText('Sign in to KaiPay'); expect(screen.queryByRole('status')).toBeNull();
  });
  it.each([
    [429, 'RATE_LIMITED', 'Temporarily unavailable; try again later'],
    [0, 'NETWORK_ERROR', 'KaiPay gave no valid answer, so the result of the request is not known.'],
    [500, 'INTERNAL_ERROR', 'An unexpected internal server error occurred'],
    [502, undefined, 'Request failed with status 502'],
  ])('does not blame the credentials for a sign-in that ended with %s', async (status, code, said) => {
    const server = new Server(); server.hold = (request) => request.path === '/v1/auth/login';
    mount(); await login('alice');
    await waitFor(() => expect(server.requests.some((request) => request.path === '/v1/auth/login')).toBe(true));
    const attempt = server.requests.find((request) => request.path === '/v1/auth/login')!;
    if (status) attempt.resolve(new Response(code ? JSON.stringify({ status, code, message: said }) : '<html>Bad gateway</html>', { status }));
    else attempt.reject(new TypeError('Failed to fetch'));
    expect((await screen.findByRole('alert')).textContent).toBe(said);
  });
  it('keeps the chosen merchant when a hidden tab comes back, but not for another user or after signing out', async () => {
    const second = { id: 'second-merchant', name: 'Second merchant' };
    const both = (username: string): SessionUser => ({ ...user(username), merchants: [sharedMerchant, second] });
    const server = new Server(); server.current = both('alice');
    window.history.replaceState({}, '', '/payouts');
    render(<App />);
    const choice = async () => (await screen.findByLabelText('Active merchant') as HTMLSelectElement).value;
    const comeBack = () => fireEvent(document, new Event('visibilitychange'));
    expect(await choice()).toBe(sharedMerchant.id);
    fireEvent.change(screen.getByLabelText('Active merchant'), { target: { value: second.id } });
    comeBack();
    expect(screen.queryByLabelText('Active merchant')).toBeNull();
    expect(await choice()).toBe(second.id);
    // Also when the session could not be checked at first. That says nothing about the user.
    server.hold = (request) => { if (request.path !== '/v1/auth/me') return false; request.resolve(unavailable()); return true; };
    comeBack(); await screen.findByRole('heading', { name: 'KaiPay is temporarily unavailable' });
    server.hold = () => false; fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    expect(await choice()).toBe(second.id);
    await waitFor(() => expect(server.requests[server.requests.length - 1].headers.get('X-Merchant-Id')).toBe(second.id));
    // Only while the server still names it as a membership.
    server.current = user('alice'); comeBack();
    await screen.findByText('Assigned merchant');
    server.current = both('alice'); comeBack();
    fireEvent.change(await screen.findByLabelText('Active merchant'), { target: { value: second.id } });
    server.current = both('bob'); comeBack();
    expect(await choice()).toBe(sharedMerchant.id);
    fireEvent.change(screen.getByLabelText('Active merchant'), { target: { value: second.id } });
    fireEvent.click(screen.getByRole('button', { name: 'Sign out' }));
    server.hold = (request) => request.path === '/v1/auth/login';
    await login('bob');
    await waitFor(() => expect(server.requests.some((request) => request.path === '/v1/auth/login')).toBe(true));
    server.current = both('bob');
    server.requests.find((request) => request.path === '/v1/auth/login')!.resolve(response(null, 204));
    expect(await choice()).toBe(sharedMerchant.id);
  });
  it.each([
    ['could not be checked', () => new Response('<html>Bad gateway</html>', { status: 502 }), /Unable to verify session/],
    ['had ended when KaiPay was available again', unavailable, 'KaiPay is temporarily unavailable'],
  ])('keeps the chosen merchant when the user signs in again because the session %s', async (_why, answer, notice) => {
    const second = { id: 'second-merchant', name: 'Second merchant' };
    const alice: SessionUser = { ...user('alice'), merchants: [sharedMerchant, second] };
    const server = new Server(); server.current = alice;
    window.history.replaceState({}, '', '/payouts');
    render(<App />);
    fireEvent.change(await screen.findByLabelText('Active merchant'), { target: { value: second.id } });
    server.hold = (request) => { if (request.path !== '/v1/auth/me') return false; request.resolve(answer()); return true; };
    fireEvent(document, new Event('visibilitychange'));
    await screen.findByText(notice);
    server.hold = (request) => { if (request.path !== '/v1/auth/login') return false; server.current = alice; request.resolve(response(null, 204)); return true; };
    server.current = null;
    if (answer === unavailable) fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    await login('alice');
    expect((await screen.findByLabelText('Active merchant') as HTMLSelectElement).value).toBe(second.id);
  });
  it('keeps a refund that is being sent when a hidden tab comes back, but not after signing out or for another user', async () => {
    const server = new Server(); server.current = user('alice');
    const path = '/v1/payments/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';
    window.history.replaceState({}, '', path.slice(3));
    const time = '2026-10-13T12:00:00Z';
    server.hold = (request) => {
      if (request.path.startsWith('/v1/auth')) return false;
      if (request.init.method === 'POST') return true;
      if (request.path === path) request.resolve(response({ id: path.slice(13), merchantId: sharedMerchant.id, customerId: 'customer', amountCents: 10000,
        currency: 'MYR', status: 'CAPTURED', idempotencyKey: 'payment-key', metadata: {}, version: 1, createdAt: time, updatedAt: time }));
      else if (request.path === `${path}/refunds`) request.resolve(response([]));
      else if (request.path.startsWith('/v1/webhooks')) request.resolve(response({ content: [] }));
      else return false;
      return true;
    };
    const sent = () => server.requests.filter((request) => request.path === `${path}/refunds` && request.init.method === 'POST');
    const key = () => (screen.getByLabelText('Idempotency Key') as HTMLInputElement).value;
    const open = async () => fireEvent.click((await screen.findAllByRole('button', { name: 'Issue Refund' }))[0]);
    render(<App />);
    await open();
    fireEvent.change(screen.getByRole('spinbutton'), { target: { value: '25.00' } });
    fireEvent.click(screen.getByRole('button', { name: 'Process Refund' }));
    await waitFor(() => expect(sent()).toHaveLength(1));
    fireEvent(document, new Event('visibilitychange'));
    await screen.findByText(/It is not known yet whether this refund was made/);
    await open();
    expect((screen.getByRole('spinbutton') as HTMLInputElement).value).toBe('25.00');
    fireEvent.click(screen.getByRole('button', { name: 'Process Refund' }));
    await waitFor(() => expect(sent()).toHaveLength(2));
    expect(sent()[1].headers.get('Idempotency-Key')).toBe(sent()[0].headers.get('Idempotency-Key'));
    expect(sent()[1].init.body).toBe(sent()[0].init.body);
    const expectNothingKept = async () => {
      await open();
      expect(screen.queryByText(/It is not known yet/)).toBeNull();
      expect(key()).not.toBe(sent()[0].headers.get('Idempotency-Key'));
    };
    server.current = user('bob'); fireEvent(document, new Event('visibilitychange'));
    await expectNothingKept();
    fireEvent.click(screen.getByRole('button', { name: 'Process Refund' }));
    await waitFor(() => expect(sent()).toHaveLength(3));
    fireEvent.click(screen.getByRole('button', { name: 'Sign out' }));
    await login('bob');
    await expectNothingKept();
    expect(key()).not.toBe(sent()[2].headers.get('Idempotency-Key'));
  });
  it('says that nothing could be loaded without a network connection, not that there is nothing', async () => {
    const server = new Server(); server.current = user('alice');
    window.history.replaceState({}, '', '/payments');
    server.hold = (request) => { if (!request.path.startsWith('/v1/payments')) return false; request.reject(new TypeError('Failed to fetch')); return true; };
    onlineManager.setOnline(false);
    try {
      render(<App />);
      await screen.findByText(/^Failed to load payments/, {}, { timeout: 4000 });
      expect(screen.queryByText('No matching payments found')).toBeNull();
    } finally { onlineManager.setOnline(true); }
  });
  it('does not blame the credentials when KaiPay is unavailable during a sign-in', async () => {
    const server = new Server();
    mount(); await screen.findByText('Sign in to KaiPay');
    server.hold = (request) => { if (request.path !== '/v1/auth/login') return false; request.resolve(unavailable()); return true; };
    await login('alice'); await screen.findByRole('heading', { name: 'KaiPay is temporarily unavailable' });
    expect(screen.queryByText(/Check your credentials/)).toBeNull();
    server.hold = () => false; fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    await screen.findByText('Sign in to KaiPay'); expect(screen.queryByText(/expired/)).toBeNull();
    await login('alice'); await screen.findByText('private-alice');
  });
  it('keeps the same user, page and query client on ordinary focus, with fresh CSRF and data', async () => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    server.csrf = 'new-mask-same-session'; fireEvent(window, new Event('focus'));
    expect(screen.getByText('private-alice')).toBeTruthy();
    await waitFor(() => expect(server.requests.filter((request) => request.path === '/v1/private')).toHaveLength(2));
    expect(seenClients).toHaveLength(1);
    fireEvent.click(screen.getByText('Mutate')); await screen.findByText('mutation-alice');
    expect(server.requests.find((request) => request.path === '/v1/mutate')!.headers.get('X-CSRF-TOKEN')).toBe('new-mask-same-session');
  });
  it('restores the same user with fresh CSRF and a fresh query client in a tab that was hidden', async () => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    server.csrf = 'new-mask-same-session'; fireEvent(document, new Event('visibilitychange'));
    expect(screen.queryByText('private-alice')).toBeNull(); await screen.findByText('private-alice');
    expect(seenClients).toHaveLength(2); expect(server.requests.some((request) => request.path === '/v1/auth/login')).toBe(false);
    fireEvent.click(screen.getByText('Mutate')); await screen.findByText('mutation-alice');
    expect(server.requests.find((request) => request.path === '/v1/mutate')!.headers.get('X-CSRF-TOKEN')).toBe('new-mask-same-session');
  });
  it('fences an obsolete focus response when another tab completes a newer transition', async () => {
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    server.hold = (request) => request.path === '/v1/auth/me'; fireEvent(window, new Event('focus'));
    await waitFor(() => expect(server.requests.filter((request) => request.path === '/v1/auth/me')).toHaveLength(2));
    const obsolete = server.requests.filter((request) => request.path === '/v1/auth/me')[1];
    const remote = new TabChannel('kaipay-auth-transition'); act(() => remote.postMessage({ phase: 'begin' }));
    server.current = user('bob'); server.hold = () => false; act(() => remote.postMessage({ phase: 'complete' }));
    await screen.findByText('private-bob'); await act(async () => obsolete.resolve(response(user('alice'))));
    expect(screen.queryByText('Identity alice')).toBeNull(); expect(screen.getByText('private-bob')).toBeTruthy();
  });
  it('revalidates immediately on becoming visible even when BroadcastChannel is unavailable', async () => {
    vi.stubGlobal('BroadcastChannel', undefined);
    const server = new Server(); server.current = user('alice'); mount(); await screen.findByText('private-alice');
    server.current = user('bob'); fireEvent(document, new Event('visibilitychange'));
    expect(screen.queryByText('private-alice')).toBeNull(); await screen.findByText('private-bob');
  });

});
