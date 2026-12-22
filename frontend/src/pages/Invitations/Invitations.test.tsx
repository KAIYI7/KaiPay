import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { QueryClient } from '@tanstack/react-query';
import { App } from '../../App';
import { resetSessionTransport } from '../../api/fetchClient';
import { SessionUser } from '../../context/AuthContext';
import { Invitation } from '../../models/invitation';
import { AdminApplication } from '../../models/onboarding';

const admin: SessionUser = { id: 'user-admin', username: 'first.admin', roles: ['ADMIN'], merchants: [] };
const applicant: SessionUser = { id: 'user-applicant', username: 'applicant', roles: ['MERCHANT'], merchants: [] };
const at = '2026-12-21T01:00:00Z';
const later = '2026-12-22T01:00:00Z';
const code = '0011-2233-4455-6677-8899-aabb-ccdd-eeff';
const openId = '60000000-0000-0000-0000-000000000001';
const applicationId = '70000000-0000-0000-0000-000000000001';
const password = 'chosen-by-the-person-1';

function invitation(username: string, status: Invitation['status'], overrides: Partial<Invitation> = {}): Invitation {
  return { invitationId: openId, username, status, invitedBy: { userId: admin.id, username: admin.username }, createdAt: at, expiresAt: later,
    closedAt: status === 'OPEN' ? null : at, ...overrides };
}
function page<T>(content: T[]) {
  return { content, totalElements: content.length, totalPages: 1, size: 20, number: 0, first: true, last: true, empty: !content.length };
}
class Failure { constructor(public status: number, public message = '') {} }
interface Request { method: string; path: string; body: Record<string, unknown> | undefined; headers: Headers }

/** Answers the session routes itself and everything else through answer. Status 0 breaks the connection. */
class Server {
  requests: Request[] = [];
  csrfCalls = 0;
  failCsrf = false;
  constructor(public user: SessionUser | null, public answer: (request: Request) => unknown = () => page([])) {
    vi.stubGlobal('fetch', vi.fn((input: RequestInfo | URL, init: RequestInit = {}) => new Promise<Response>((resolve, reject) => {
      const headers = new Headers(init.headers);
      const raw = init.body ? String(init.body) : '';
      const body = !raw ? undefined : headers.get('Content-Type')?.startsWith('application/x-www-form-urlencoded') ?
        Object.fromEntries(new URLSearchParams(raw)) : JSON.parse(raw);
      const request = { method: init.method || 'GET', path: String(input), body, headers };
      const reply = (data: unknown, status = 200) => resolve(new Response(status === 204 ? null : JSON.stringify(status < 400 ? { data } : { message: data }), { status }));
      if (request.path === '/v1/auth/csrf' && this.failCsrf) { reject(new TypeError('Failed to fetch')); return; }
      if (request.path === '/v1/auth/csrf') { this.csrfCalls++; reply({ token: 'csrf-' + this.csrfCalls, headerName: 'X-CSRF-TOKEN' }); return; }
      if (request.path === '/v1/auth/me') { if (this.user) reply(this.user); else reply('', 401); return; }
      this.requests.push(request);
      const data = this.answer(request);
      if (data instanceof Failure && !data.status) reject(new TypeError('Failed to fetch'));
      else if (data instanceof Failure) reply(data.message, data.status);
      else if (data === null) reply(null, 204);
      else reply(data);
    })));
  }
  get posts() { return this.requests.filter((request) => request.method === 'POST'); }
  get lists() { return this.requests.filter((request) => request.method === 'GET' && request.path.startsWith('/v1/admin/invitations')); }
}
/** Two tabs of one browser, as in AuthContext.test.tsx. */
class TabChannel {
  static instances: TabChannel[] = [];
  onmessage: ((event: MessageEvent<unknown>) => void) | null = null;
  constructor(public name: string) { TabChannel.instances.push(this); }
  postMessage(data: unknown) {
    TabChannel.instances.filter((peer) => peer !== this && peer.name === this.name).forEach((peer) => peer.onmessage?.({ data } as MessageEvent<unknown>));
  }
  close() { TabChannel.instances = TabChannel.instances.filter((peer) => peer !== this); }
}
function open(path: string) { window.history.replaceState({}, '', path); render(<App />); }
const type = (label: string | RegExp, value: string) => fireEvent.change(screen.getByLabelText(label), { target: { value } });
const writeText = vi.fn<(text: string) => Promise<void>>();
function invitations(server: () => Server, created = invitation('new.user', 'OPEN')) {
  return (request: Request) => request.method === 'POST' ? { invitation: created, setupCode: code } :
    page(server().posts.length ? [created] : []);
}
async function invite(username: string) {
  type('Username', username);
  fireEvent.click(screen.getByRole('button', { name: 'Create invitation' }));
}

beforeEach(() => {
  vi.stubGlobal('BroadcastChannel', undefined);
  writeText.mockReset();
  Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true });
});
afterEach(() => {
  cleanup(); resetSessionTransport(); vi.unstubAllGlobals(); vi.restoreAllMocks(); TabChannel.instances = [];
  Reflect.deleteProperty(navigator, 'clipboard');
  localStorage.clear(); sessionStorage.clear();
});

describe('inviting a merchant user', () => {
  it('is in the administrator sidebar and lists invitations without operator-made accounts', async () => {
    const server = new Server(admin, () => page([invitation('waiting.one', 'OPEN'),
      invitation('done.one', 'ACCEPTED', { invitationId: 'accepted' }),
      invitation('stopped.one', 'CANCELLED', { invitationId: 'cancelled', cancelledBy: { userId: 'user-other', username: 'second.admin' } })]));
    open('/admin/applications');
    fireEvent.click(await screen.findByRole('link', { name: 'Merchant users' }));
    const table = await screen.findByRole('region', { name: 'Invitations table' });
    expect(within(table).getAllByRole('row').map((row) => row.querySelector('td')?.textContent).slice(1)).toEqual(['waiting.one', 'done.one', 'stopped.one']);
    expect(within(table).getAllByRole('button').map((button) => button.getAttribute('aria-label'))).toEqual(['Cancel the invitation for waiting.one']);
    expect(within(table).getByText('by second.admin')).toBeTruthy();
    expect(screen.getByText('Accounts made with the operator command are not listed here.')).toBeTruthy();
    expect(screen.getByText(/You see the code, so you could use it yourself/)).toBeTruthy();
    expect(server.lists[0].path).toBe('/v1/admin/invitations?page=0&size=20');
  });

  it('shows the code once, reports copying only when the browser allows it, and keeps it out of storage', async () => {
    const clients: QueryClient[] = [];
    const mount = QueryClient.prototype.mount;
    vi.spyOn(QueryClient.prototype, 'mount').mockImplementation(function (this: QueryClient) { clients.push(this); return mount.call(this); });
    let server: Server | undefined;
    server = new Server(admin, invitations(() => server!));
    open('/admin/invitations');
    await screen.findByText('No invitations yet.');
    await invite('new.user');

    expect(await screen.findByText(code)).toBeTruthy();
    expect(document.activeElement?.textContent).toBe('Shown once. Copy it before you leave this window.');
    expect(server.posts[0]).toMatchObject({ path: '/v1/admin/invitations', body: { username: 'new.user' } });
    expect(server.posts[0].headers.get('X-CSRF-TOKEN')).toMatch(/^csrf-/);
    await waitFor(() => expect(server.lists).toHaveLength(2));

    writeText.mockRejectedValueOnce(new Error('denied'));
    fireEvent.click(screen.getByRole('button', { name: 'Copy the setup code' }));
    expect(await screen.findByText('Copying failed. Select the code and copy it yourself.')).toBeTruthy();
    expect(screen.queryByText('Copied.')).toBeNull();
    writeText.mockResolvedValueOnce();
    fireEvent.click(screen.getByRole('button', { name: 'Copy the setup code' }));
    expect(await screen.findByText('Copied.')).toBeTruthy();
    expect(writeText).toHaveBeenCalledWith(code);

    // Neither query results nor mutation results of the query library hold the code; the list query is there.
    const cached = JSON.stringify(clients.flatMap((client) => [...client.getQueryCache().getAll().map((query) => query.state.data),
      ...client.getMutationCache().getAll().map((mutation) => mutation.state.data)]));
    expect(cached).toContain('new.user');
    const stored = [...Object.values(localStorage), ...Object.values(sessionStorage), window.location.href, document.title, cached].join(' ');
    expect(stored).not.toContain(code);
    expect(stored.replace(/-/g, '')).not.toContain(code.replace(/-/g, ''));
  });

  it('keeps the code when a visible window regains focus, and loses it when the page is left or the tab was hidden', async () => {
    let server: Server | undefined;
    server = new Server(admin, invitations(() => server!));
    open('/admin/invitations');
    await screen.findByText('No invitations yet.');
    await invite('new.user');
    await screen.findByText(code);

    fireEvent.click(screen.getByRole('link', { name: 'Merchant applications' }));
    fireEvent.click(await screen.findByRole('link', { name: 'Merchant users' }));
    expect(await screen.findByRole('button', { name: 'Create invitation' })).toBeTruthy();
    expect(screen.queryByText(code)).toBeNull();

    await invite('new.user');
    await screen.findByText(code);
    const reads = server.lists.length;
    act(() => { window.dispatchEvent(new Event('focus')); });
    await waitFor(() => expect(server!.lists.length).toBeGreaterThan(reads));
    expect(screen.getByText(code)).toBeTruthy();
    act(() => { document.dispatchEvent(new Event('visibilitychange')); });
    expect(await screen.findByRole('button', { name: 'Create invitation' })).toBeTruthy();
    expect(screen.queryByText(code)).toBeNull();
  });

  it('Done hides the code and returns to the username field', async () => {
    let server: Server | undefined;
    server = new Server(admin, invitations(() => server!));
    open('/admin/invitations');
    await screen.findByText('No invitations yet.');
    await invite('new.user');
    fireEvent.click(await screen.findByRole('button', { name: 'Done' }));
    expect(screen.queryByText(code)).toBeNull();
    await waitFor(() => expect(document.activeElement).toBe(screen.getByLabelText('Username')));
  });

  it('checks the username before sending and shows why the server refused one', async () => {
    const server = new Server(admin, (request) => request.method === 'POST' ?
      new Failure(409, 'There is already an open invitation for taken.one. Cancel it first to make a new code') : page([]));
    open('/admin/invitations');
    await screen.findByText('No invitations yet.');
    await invite('Bad Name');
    expect(screen.getByRole('alert').textContent).toBe('Use 3 to 50 characters: lowercase letters, digits, dots, hyphens and underscores.');
    expect(document.activeElement).toBe(screen.getByLabelText('Username'));
    expect(server.posts).toHaveLength(0);

    await invite('taken.one');
    expect((await screen.findByRole('alert')).textContent).toBe('There is already an open invitation for taken.one. Cancel it first to make a new code');
    expect(screen.queryByText('Shown once. Copy it before you leave this window.')).toBeNull();
  });

  it('after a lost answer says the code was not shown and reloads the list', async () => {
    const server = new Server(admin, (request) => request.method === 'POST' ? new Failure(0) : page([]));
    open('/admin/invitations');
    await screen.findByText('No invitations yet.');
    await invite('lost.answer');
    expect((await screen.findByRole('alert')).textContent).toMatch(/could not confirm whether the invitation was made. If it is listed as open, cancel it/);
    await waitFor(() => expect(server.lists).toHaveLength(2));
    expect(screen.queryByText('Shown once. Copy it before you leave this window.')).toBeNull();
  });

  it('cancels an open invitation and shows a refusal', async () => {
    let refuse = false;
    const server = new Server(admin, (request) => request.method === 'POST' ?
      (refuse ? new Failure(409, 'The invitation is already ACCEPTED') : invitation('waiting.one', 'CANCELLED')) : page([invitation('waiting.one', 'OPEN')]));
    open('/admin/invitations');
    fireEvent.click(await screen.findByRole('button', { name: 'Cancel the invitation for waiting.one' }));
    await waitFor(() => expect(server.lists).toHaveLength(2));
    expect(server.posts[0].path).toBe(`/v1/admin/invitations/${openId}/cancel`);
    expect(screen.queryByRole('alert')).toBeNull();

    refuse = true;
    fireEvent.click(screen.getByRole('button', { name: 'Cancel the invitation for waiting.one' }));
    expect((await screen.findByRole('alert')).textContent).toBe('The invitation is already ACCEPTED');
  });

  it('is not open to merchant users', async () => {
    new Server(applicant);
    open('/admin/invitations');
    expect(await screen.findByText('You do not have permission to view this page.')).toBeTruthy();
    expect(within(screen.getByRole('complementary')).queryByRole('link', { name: 'Merchant users' })).toBeNull();
  });
});

describe('using a setup code', () => {
  async function fill(values: { username?: string; code?: string; password?: string; repeat?: string } = {}) {
    await screen.findByRole('heading', { name: 'Set your password' });
    type('Username', values.username ?? 'new.user'); type('Setup code', values.code ?? code.toUpperCase().replace(/-/g, ' '));
    type('New password', values.password ?? password); type('Repeat the new password', values.repeat ?? values.password ?? password);
  }
  const send = () => fireEvent.click(screen.getByRole('button', { name: 'Set password' }));

  it('is linked from the sign-in page', async () => {
    new Server(null);
    open('/payments');
    await screen.findByText('Sign in to KaiPay');
    expect(screen.getByRole('link', { name: 'Set your password' }).getAttribute('href')).toBe('/setup');
  });

  it('sets the password with a fresh token and a form, does not sign in, and says so on the sign-in page', async () => {
    const server = new Server(null, () => null);
    open('/setup');
    await fill({ username: ' New.User ' });
    const before = server.csrfCalls;
    send();
    expect(await screen.findByText('Your password is set. Sign in with your username and new password.')).toBeTruthy();
    expect(screen.getByText('Sign in to KaiPay')).toBeTruthy();
    expect(window.location.pathname).toBe('/');
    expect(server.csrfCalls).toBe(before + 1);
    const accept = server.posts[0];
    expect(accept.path).toBe('/v1/auth/accept-invitation');
    expect(accept.headers.get('Content-Type')).toBe('application/x-www-form-urlencoded');
    expect(accept.headers.get('X-CSRF-TOKEN')).toBe('csrf-' + server.csrfCalls);
    expect(accept.body).toEqual({ username: 'new.user', code: code.toUpperCase().replace(/-/g, ' '), password });
    expect(server.requests).toHaveLength(1);
  });

  it.each([
    ['different passwords', { repeat: 'another-password-1' }, 'The two passwords are different.'],
    ['a short password', { password: 'eleven-char' }, 'Choose a password of at least 12 characters and at most 72 bytes.'],
    ['more than 72 bytes', { password: 'ü'.repeat(37) }, 'Choose a password of at least 12 characters and at most 72 bytes.'],
    ['no code', { code: ' ' }, 'Enter your username and the setup code.'],
  ])('refuses %s before sending', async (_name, values, message) => {
    const server = new Server(null, () => null);
    open('/setup');
    await fill(values);
    send();
    expect((await screen.findByRole('alert')).textContent).toBe(message);
    expect(server.posts).toHaveLength(0);
  });

  it('accepts exactly 72 bytes', async () => {
    const server = new Server(null, () => null);
    open('/setup');
    await fill({ password: 'ü'.repeat(36) });
    send();
    await screen.findByText('Sign in to KaiPay');
    expect(server.posts).toHaveLength(1);
  });

  it.each([
    [422, "This username and setup code don't match an open invitation. Check both, or ask an administrator for a new code", true],
    [0, 'KaiPay could not confirm whether your account was created.', true],
    [409, 'This username is no longer available. Ask an administrator for a new invitation', false],
    [429, 'Temporarily unavailable; try again later', false],
  ])('after a %s answer shows the reason and suggests signing in only when the account may exist', async (status, message, suggest) => {
    new Server(null, () => new Failure(status, message));
    open('/setup');
    await fill();
    send();
    const alert = await screen.findByRole('alert');
    expect(alert.textContent).toContain(message);
    expect(within(alert).queryByRole('link', { name: 'Sign in' }) !== null).toBe(suggest);
    expect((screen.getByLabelText('Setup code') as HTMLInputElement).value).not.toBe('');
  });

  it('says nothing was sent when the fresh token cannot be fetched', async () => {
    const server = new Server(null, () => null);
    open('/setup');
    await fill();
    server.failCsrf = true;
    send();
    const alert = await screen.findByRole('alert');
    expect(alert.textContent).toBe('KaiPay could not be reached, so nothing was sent. Try again.');
    expect(within(alert).queryByRole('link', { name: 'Sign in' })).toBeNull();
    expect(server.posts).toHaveLength(0);
  });

  it('clears the passwords when the server refuses them', async () => {
    new Server(null, () => new Failure(400, 'Passwords must have at least 12 characters'));
    open('/setup');
    await fill();
    send();
    expect((await screen.findByRole('alert')).textContent).toBe('Passwords must have at least 12 characters');
    expect((screen.getByLabelText('New password') as HTMLInputElement).value).toBe('');
    expect((screen.getByLabelText('Repeat the new password') as HTMLInputElement).value).toBe('');
  });

  it('keeps the form when the window regains focus and empties it when another tab signs in or out', async () => {
    vi.stubGlobal('BroadcastChannel', TabChannel);
    const server = new Server(null, () => null);
    open('/setup');
    await fill();
    const checks = server.csrfCalls;
    act(() => { window.dispatchEvent(new Event('focus')); });
    expect((screen.getByLabelText('Setup code') as HTMLInputElement).value).not.toBe('');
    expect(server.csrfCalls).toBe(checks);

    const otherTab = new TabChannel('kaipay-auth-transition');
    act(() => otherTab.postMessage({ phase: 'begin' }));
    act(() => otherTab.postMessage({ phase: 'complete' }));
    await waitFor(() => expect(server.csrfCalls).toBe(checks + 1));
    expect((await screen.findByLabelText('Setup code') as HTMLInputElement).value).toBe('');
    expect((screen.getByLabelText('Username') as HTMLInputElement).value).toBe('');
  });

  it('sends a signed-in user to their home page', async () => {
    new Server(admin);
    open('/setup');
    await waitFor(() => expect(window.location.pathname).toBe('/events/outbox'));
    expect(screen.queryByRole('heading', { name: 'Set your password' })).toBeNull();
  });
});

describe('the review page shows who invited the applicant', () => {
  function review(overrides: Partial<AdminApplication>): AdminApplication {
    return { applicationId, status: 'PENDING_APPROVAL', version: 3, applicant: { userId: applicant.id, username: 'applicant' },
      details: { legalName: 'Synthetic Books', businessType: 'RETAIL', registrationNumber: 'SIM-12345678', contactEmail: 'owner@example.com',
        website: null, description: 'Sells made-up books' }, registryCheck: 'MATCH', merchantsWithSameName: [], createdAt: at, updatedAt: at,
      recommendedBy: { userId: 'user-reviewer', username: 'reviewer' }, history: [], ...overrides };
  }
  it.each([
    ['the recommender', { userId: 'user-reviewer', username: 'reviewer' }, 'reviewer', true],
    ['another administrator', { userId: 'user-other', username: 'other.admin' }, 'other.admin', false],
    ['nobody', null, 'Nobody: the operator command created this account', false],
  ])('when %s invited them', async (_name, inviter, shown, warned) => {
    new Server(admin, () => review({ applicantInvitedBy: inviter }));
    open(`/admin/applications/${applicationId}`);
    const term = await screen.findByText('Invited by');
    expect(term.nextElementSibling?.textContent).toBe(shown);
    expect(screen.queryByRole('note')?.textContent ?? '').toContain(warned ? 'reviewer invited the applicant and also recommended this application' : '');
    expect(!!screen.queryByRole('note')).toBe(warned);
  });
  it.each([['PENDING_APPROVAL', true], ['APPROVED', false]] as const)('and asks to check before approving only while that is possible: %s', async (status, asked) => {
    new Server(admin, () => review({ status, applicantInvitedBy: { userId: 'user-reviewer', username: 'reviewer' } }));
    open(`/admin/applications/${applicationId}`);
    expect((await screen.findByRole('note')).textContent?.includes('before you approve')).toBe(asked);
  });
});
