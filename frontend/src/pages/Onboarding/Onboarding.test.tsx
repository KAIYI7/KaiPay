import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App } from '../../App';
import { resetSessionTransport } from '../../api/fetchClient';
import { SessionUser } from '../../context/AuthContext';
import { AdminApplication, ApplicantApplication, ApplicationDetails, ApplicationStatus } from '../../models/onboarding';
import { clearDraft, validate } from './ApplicationForm';

const id = '70000000-0000-0000-0000-000000000001';
const olderId = '70000000-0000-0000-0000-000000000002';
const thirdId = '70000000-0000-0000-0000-000000000003';
const merchant = { id: '80000000-0000-0000-0000-000000000001', name: 'Synthetic Books' };
const other = { id: '80000000-0000-0000-0000-000000000002', name: 'Assigned merchant' };
const customerId = '90000000-0000-0000-0000-000000000001';
const at = '2026-12-16T01:00:00Z';
const details: ApplicationDetails = { legalName: 'Synthetic Books', businessType: 'RETAIL', registrationNumber: 'SIM-12345678',
  contactEmail: 'owner@example.com', website: 'https://example.com/shop', description: 'Sells made-up books' };

const applicant: SessionUser = { id: 'user-applicant', username: 'applicant', roles: ['MERCHANT'], merchants: [] };
const reviewer: SessionUser = { id: 'user-reviewer', username: 'reviewer', roles: ['ADMIN'], merchants: [] };
const approver: SessionUser = { id: 'user-approver', username: 'approver', roles: ['ADMIN'], merchants: [] };

function application(status: ApplicationStatus, overrides: Partial<ApplicantApplication> = {}): ApplicantApplication {
  return { applicationId: id, status, version: 3, details, createdAt: at, updatedAt: at, history: [{ status: 'SUBMITTED', createdAt: at }], ...overrides };
}
function adminApplication(status: ApplicationStatus, overrides: Partial<AdminApplication> = {}): AdminApplication {
  return { applicationId: id, status, version: 3, applicant: { userId: applicant.id, username: 'applicant' }, details, registryCheck: 'MATCH',
    merchantsWithSameName: [], recommendedBy: status === 'PENDING_APPROVAL' ? { userId: reviewer.id, username: 'reviewer' } : null,
    createdAt: at, updatedAt: at,
    history: [{ status: 'SUBMITTED', registryCheck: 'MATCH', actor: { userId: applicant.id, username: 'applicant' }, createdAt: at }], ...overrides };
}
function page(content: { details: ApplicationDetails }[], totalElements = content.length) {
  return { content: content.map((item) => ({ ...item, legalName: item.details.legalName })), totalElements, totalPages: Math.ceil(totalElements / 20),
    size: 20, number: 0, first: true, last: totalElements <= 20, empty: !content.length };
}
class Failure { constructor(public status: number, public message: string) {} }
interface Request { method: string; path: string; body: unknown; headers: Headers }

/** Signs in as the given user and answers the onboarding routes. Undefined leaves a request open; status 0 breaks the connection. */
class Server {
  requests: Request[] = [];
  constructor(public user: SessionUser | null, public answer: (request: Request) => unknown) {
    vi.stubGlobal('fetch', vi.fn((input: RequestInfo | URL, init: RequestInit = {}) => new Promise<Response>((resolve, reject) => {
      const request = { method: init.method || 'GET', path: String(input), body: init.body ? JSON.parse(String(init.body)) : undefined, headers: new Headers(init.headers) };
      const reply = (data: unknown, status = 200) => resolve(new Response(status === 204 ? null : JSON.stringify(status < 400 ? { data } : { message: data }), { status }));
      if (request.path === '/v1/auth/csrf') { reply({ token: 'csrf', headerName: 'X-CSRF-TOKEN' }); return; }
      if (request.path === '/v1/auth/me') { if (this.user) reply(this.user); else reply('', 401); return; }
      if (request.path === '/v1/auth/logout') { this.user = null; reply(null, 204); return; }
      this.requests.push(request);
      const data = request.path.includes('/onboarding/') ? this.answer(request) : page([]);
      if (data instanceof Failure && !data.status) reject(new TypeError(data.message));
      else if (data instanceof Failure) reply(data.message, data.status); else if (data !== undefined) reply(data);
    })));
  }
  get posts() { return this.requests.filter((request) => request.method === 'POST'); }
}
function open(path: string) { window.history.replaceState({}, '', path); render(<App />); }
const button = (name: string | RegExp) => screen.getByRole('button', { name }) as HTMLButtonElement;
const type = (label: string | RegExp, value: string) => fireEvent.change(screen.getByLabelText(label), { target: { value } });
function fill() {
  type('Legal name', ' Synthetic Books '); type('Business type', 'RETAIL'); type('Registration number', 'SIM-12345678');
  type('Contact email', 'owner@example.com'); type('What the business does', 'Sells made-up books');
  fireEvent.click(screen.getByLabelText(/details are made up/)); fireEvent.click(screen.getByLabelText(/details are complete/));
}
beforeEach(() => { vi.stubGlobal('BroadcastChannel', undefined); });
afterEach(() => { cleanup(); clearDraft(); resetSessionTransport(); vi.unstubAllGlobals(); });

describe('applying for a merchant', () => {
  it.each(['/', '/payments', '/ledger'])('takes a user without a merchant from %s to the application form', async (path) => {
    const server = new Server(applicant, () => page([])); open(path);
    expect(await screen.findByLabelText('Legal name')).toBeTruthy();
    expect(window.location.pathname).toBe('/applications');
    expect(screen.getByText(/no active merchant yet/)).toBeTruthy();
    expect(within(screen.getByRole('complementary')).getAllByRole('link').map((link) => link.textContent)).toEqual(['Merchant applications']);
    expect(server.requests.every((request) => request.path.startsWith('/v1/onboarding/applications') && !request.headers.has('X-Merchant-Id'))).toBe(true);
  });

  it('marks every missing field, focuses the first and sends nothing', async () => {
    const server = new Server(applicant, () => page([])); open('/applications');
    fireEvent.click(await screen.findByRole('button', { name: 'Submit application' }));
    const name = screen.getByLabelText('Legal name');
    expect(document.activeElement).toBe(name);
    expect(name.getAttribute('aria-invalid')).toBe('true');
    expect(document.getElementById(name.getAttribute('aria-describedby')!)!.textContent).toBe('Enter a legal name.');
    expect(screen.getByText('Confirm that the details are made up.')).toBeTruthy();
    expect(screen.getByText('Confirm that the details are complete.')).toBeTruthy();
    type('Legal name', 'Synthetic Books');
    expect(name.getAttribute('aria-invalid')).toBeNull();
    expect(server.posts).toHaveLength(0);
  });

  it('submits trimmed details, shows the new application and later starts an empty form', async () => {
    let current: ApplicantApplication | undefined;
    const server = new Server(applicant, ({ method, path }) => {
      if (method === 'POST') current = application('SUBMITTED', { version: 1 });
      return method === 'POST' || path.includes(id) ? current : page(current ? [current] : []);
    });
    open('/applications'); await screen.findByLabelText('Legal name'); fill(); fireEvent.click(button('Submit application'));
    expect(await screen.findByText(/Waiting for an administrator to start the review/)).toBeTruthy();
    expect(server.posts).toHaveLength(1);
    expect(server.posts[0].path).toBe('/v1/onboarding/applications');
    expect(server.posts[0].headers.get('X-CSRF-TOKEN')).toBe('csrf');
    expect(server.posts[0].body).toEqual({ details: { ...details, website: null }, detailsSynthetic: true, detailsComplete: true });
    expect(screen.queryByLabelText('Legal name')).toBeNull(); expect(screen.queryByText('Apply for a merchant')).toBeNull();
    current = application('REJECTED', { reasonCode: 'DUPLICATE_APPLICATION' }); fireEvent.click(button('Refresh'));
    fireEvent.click(await screen.findByRole('button', { name: 'Start a new application' }));
    expect((screen.getByLabelText('Legal name') as HTMLInputElement).value).toBe('');
  });

  it('blocks a second submission while the first is being saved', async () => {
    const server = new Server(applicant, ({ method }) => method === 'POST' ? undefined : page([]));
    open('/applications'); await screen.findByLabelText('Legal name'); fill(); fireEvent.click(button('Submit application'));
    await waitFor(() => expect(button('Submit application').disabled).toBe(true));
    expect(button('Refresh').disabled).toBe(true);
    fireEvent.submit(button('Submit application').form!); await act(async () => {});
    expect(server.posts).toHaveLength(1);
  });

  it('shows the application that is already open when a second one is refused', async () => {
    let refused = false;
    const server = new Server(applicant, ({ method, path }) => {
      if (method === 'POST') { refused = true; return new Failure(409, `You already have an open application: ${id}`); }
      return path.includes(id) ? application('IN_REVIEW') : page(refused ? [application('IN_REVIEW')] : []);
    });
    open('/applications'); await screen.findByLabelText('Legal name'); fill(); fireEvent.click(button('Submit application'));
    expect((await screen.findByRole('alert')).textContent).toContain('You already have an open application');
    expect(await screen.findByText('An administrator is checking the details.')).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Withdraw application' })).toBeNull();
    expect(server.posts).toHaveLength(1);
  });

  it('says that the result is unknown after a server error, without showing the error', async () => {
    new Server(applicant, ({ method }) => method === 'POST' ? new Failure(500, 'PRIVATE_SERVER_ERROR') : page([]));
    open('/applications'); await screen.findByLabelText('Legal name'); fill(); fireEvent.click(button('Submit application'));
    expect((await screen.findByRole('alert')).textContent).toMatch(/could not confirm whether this was saved/);
    expect(document.body.textContent).not.toContain('PRIVATE_SERVER_ERROR');
    expect((screen.getByLabelText('Legal name') as HTMLInputElement).value).toBe(' Synthetic Books ');
  });

  it('explains requested changes and sends the corrected details with the version', async () => {
    let current = application('CHANGES_REQUESTED', { reasonCode: 'LEGAL_NAME_UNCLEAR', version: 5 });
    const server = new Server(applicant, ({ method, path }) => {
      if (method === 'POST') current = application('SUBMITTED', { version: 6, details: { ...details, legalName: 'Synthetic Books Ltd' } });
      return method === 'POST' || path.includes(id) ? current : page([current]);
    });
    open('/applications');
    expect(await screen.findByText('Reason: The legal name is unclear.')).toBeTruthy();
    expect((screen.getByLabelText('Registration number') as HTMLInputElement).value).toBe('SIM-12345678');
    type('Legal name', 'Synthetic Books Ltd');
    fireEvent.click(screen.getByLabelText(/details are made up/)); fireEvent.click(screen.getByLabelText(/details are complete/));
    fireEvent.click(button('Send again'));
    expect(await screen.findByText(/Waiting for an administrator to start the review/)).toBeTruthy();
    expect(server.posts.map((request) => [request.path, request.body])).toEqual([[`/v1/onboarding/applications/${id}/resubmit`,
      { version: 5, details: { ...details, legalName: 'Synthetic Books Ltd' }, detailsSynthetic: true, detailsComplete: true }]]);
  });

  it('asks before withdrawing and then offers a new application', async () => {
    let current = application('SUBMITTED');
    const server = new Server(applicant, ({ method, path }) => {
      if (method === 'POST') current = application('WITHDRAWN', { version: 4 });
      return method === 'POST' || path.includes(id) ? current : page([current]);
    });
    open('/applications'); fireEvent.click(await screen.findByRole('button', { name: 'Withdraw application' }));
    fireEvent.click(button('Keep it')); expect(server.posts).toHaveLength(0);
    expect(document.activeElement).toBe(button('Withdraw application')); expect(screen.queryByText(/can't reopen it/)).toBeNull();
    fireEvent.click(button('Withdraw application')); fireEvent.click(button('Yes, withdraw'));
    expect(await screen.findByRole('button', { name: 'Start a new application' })).toBeTruthy();
    expect(server.posts.map((request) => [request.path, request.body])).toEqual([[`/v1/onboarding/applications/${id}/withdraw`, { version: 3 }]]);
    expect(screen.queryByRole('button', { name: 'Withdraw application' })).toBeNull();
  });

  it('loads the new merchant after an approval and opens it, not the first merchant', async () => {
    const approved = application('APPROVED', { merchantId: merchant.id, customerId });
    const server = new Server({ ...applicant, merchants: [other] }, ({ path }) => path.includes(id) ? approved : page([approved]));
    open('/applications');
    expect(await screen.findByText(customerId)).toBeTruthy();
    expect(button('Copy Merchant ID')).toBeTruthy(); expect(button('Copy Customer ID')).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Open the Checkout simulator' })).toBeNull();
    server.user = { ...applicant, merchants: [other, { ...merchant, customer: { id: customerId, name: 'Demo Customer' } }] };
    fireEvent.click(button('Load the merchant'));
    fireEvent.click(await screen.findByRole('button', { name: 'Open the Checkout simulator' }));
    await waitFor(() => expect(window.location.pathname).toBe('/checkout-simulator'));
    expect((screen.getByRole('combobox', { name: 'Active merchant' }) as HTMLSelectElement).value).toBe(merchant.id);
    expect((screen.getByLabelText('Synthetic customer') as HTMLSelectElement).value).toBe(customerId);
  });

  it('lists earlier applications and opens one', async () => {
    const newest = application('REJECTED', { reasonCode: 'BUSINESS_NOT_SUPPORTED' });
    const older = application('WITHDRAWN', { applicationId: olderId, details: { ...details, legalName: 'Older Books' } });
    const server = new Server({ ...applicant, merchants: [other] }, ({ path }) => path.includes(olderId) ? older : path.includes(id) ? newest : page([newest, older], 21));
    open('/applications');
    expect(await screen.findByText('Reason: This kind of business is not supported.')).toBeTruthy();
    expect(screen.getByText('Apply for another business')).toBeTruthy();
    fireEvent.click(button('Older Books'));
    expect(await screen.findByText('You withdrew this application. You can start a new one.')).toBeTruthy();
    fireEvent.click(button('Next'));
    await waitFor(() => expect(server.requests.some((request) => request.path === '/v1/onboarding/applications?page=1&size=20')).toBe(true));
  });

  it('keeps a half-filled form through a session check for its own user only, until sign-out', async () => {
    const server = new Server(applicant, () => page([])); open('/applications');
    const name = async () => (await screen.findByLabelText('Legal name') as HTMLInputElement).value;
    await name(); type('Legal name', 'Half typed');
    const comeBack = async () => { fireEvent(document, new Event('visibilitychange')); expect(screen.queryByLabelText('Legal name')).toBeNull(); };
    await comeBack(); expect(await name()).toBe('Half typed');
    server.user = { ...applicant, id: 'user-second' };
    await comeBack(); expect(await name()).toBe('');
    server.user = applicant;
    await comeBack(); expect(await name()).toBe('Half typed');
    fireEvent.click(button('Sign out')); await screen.findByText('Sign in to KaiPay');
    cleanup(); server.user = applicant; render(<App />); expect(await name()).toBe('');
  });

  it.each(['withdrawn', 'rejected'])('shows a saved second application although its answer was lost, and starts empty once it is %s', async (end) => {
    let first = application('SUBMITTED', { applicationId: olderId, details: { ...details, legalName: 'Older Books' } });
    let second: ApplicantApplication | undefined;
    new Server(applicant, ({ method, path }) => {
      if (path.includes(olderId)) return method === 'POST' ? first = { ...first, status: 'WITHDRAWN' } : first;
      if (path.endsWith('/withdraw')) second = application('WITHDRAWN');
      else if (method === 'POST') { second = application('SUBMITTED'); return new Failure(0, 'PRIVATE_NETWORK_ERROR'); }
      return method === 'POST' || path.includes(id) ? second : page(second ? [second, first] : [first]);
    });
    open('/applications'); fireEvent.click(await screen.findByRole('button', { name: 'Withdraw application' })); fireEvent.click(button('Yes, withdraw'));
    fireEvent.click(await screen.findByRole('button', { name: 'Start a new application' })); fill(); fireEvent.click(button('Submit application'));
    expect(await screen.findByText(/Waiting for an administrator to start the review/)).toBeTruthy();
    expect(screen.getByRole('heading', { name: 'Synthetic Books' })).toBeTruthy(); expect(screen.queryByLabelText('Legal name')).toBeNull();
    expect(screen.getByRole('alert').textContent).toMatch(/could not confirm whether this was saved/);
    expect(document.body.textContent).not.toContain('PRIVATE_NETWORK_ERROR');
    if (end === 'withdrawn') { fireEvent.click(button('Withdraw application')); fireEvent.click(button('Yes, withdraw')); }
    else { second = application('REJECTED', { reasonCode: 'DUPLICATE_APPLICATION' }); fireEvent.click(button('Refresh')); }
    fireEvent.click(await screen.findByRole('button', { name: 'Start a new application' })); expect(screen.queryByRole('alert')).toBeNull();
    expect((screen.getByLabelText('Legal name') as HTMLInputElement).value).toBe('');
    expect((screen.getByLabelText(/details are made up/) as HTMLInputElement).checked).toBe(false);
  });

  it('shows the saved application, not the one picked from the list, when the answer was lost', async () => {
    const rejected = application('REJECTED', { applicationId: olderId, details: { ...details, legalName: 'Rejected Books' } });
    const older = application('WITHDRAWN', { applicationId: thirdId, details: { ...details, legalName: 'Older Books' } });
    let saved: ApplicantApplication | undefined;
    new Server(applicant, ({ method, path }) => {
      if (method === 'POST') { saved = application('SUBMITTED'); return new Failure(500, 'PRIVATE_SERVER_ERROR'); }
      if (path.includes(thirdId)) return older;
      return path.includes(olderId) ? rejected : path.includes(id) ? saved : page(saved ? [saved, rejected, older] : [rejected, older]);
    });
    open('/applications'); fireEvent.click(await screen.findByRole('button', { name: 'Older Books' }));
    expect(await screen.findByRole('heading', { name: 'Older Books' })).toBeTruthy();
    fireEvent.click(button('Start a new application')); fill(); fireEvent.click(button('Submit application'));
    expect(await screen.findByRole('button', { name: 'Withdraw application' })).toBeTruthy();
    expect(screen.getByRole('heading', { name: 'Synthetic Books' })).toBeTruthy(); expect(screen.queryByRole('heading', { name: 'Older Books' })).toBeNull();
  });

  it('replaces the form with the saved application even when the reload after it fails', async () => {
    let saved = false;
    new Server(applicant, ({ method }) => {
      if (method === 'POST') { saved = true; return application('SUBMITTED', { version: 1 }); }
      return saved ? new Failure(500, 'PRIVATE_SERVER_ERROR') : page([]);
    });
    open('/applications'); await screen.findByLabelText('Legal name'); fill(); fireEvent.click(button('Submit application'));
    expect(await screen.findByText(/may be out of date/, {}, { timeout: 5000 })).toBeTruthy();
    expect(screen.getByRole('heading', { name: 'Synthetic Books' })).toBeTruthy(); expect(screen.queryByLabelText('Legal name')).toBeNull();
    expect(screen.queryByText(/could not confirm/)).toBeNull();
  }, 10000);

  it('says so when only the list fails to reload after a withdrawal', async () => {
    let current = application('SUBMITTED');
    new Server(applicant, ({ method, path }) => {
      if (method === 'POST') current = application('WITHDRAWN', { version: 4 });
      return method === 'POST' || path.includes(id) ? current : current.status === 'WITHDRAWN' ? new Failure(500, 'PRIVATE_SERVER_ERROR') : page([current]);
    });
    open('/applications'); fireEvent.click(await screen.findByRole('button', { name: 'Withdraw application' })); fireEvent.click(button('Yes, withdraw'));
    expect(await screen.findByText(/may be out of date. Choose Refresh/, {}, { timeout: 5000 })).toBeTruthy();
    expect(screen.getByText('You withdrew this application. You can start a new one.')).toBeTruthy();
  }, 10000);

  it('keeps a half-typed correction through a session check and a refresh', async () => {
    const current = application('CHANGES_REQUESTED', { reasonCode: 'LEGAL_NAME_UNCLEAR' });
    new Server(applicant, ({ path }) => path.includes(id) ? current : page([current])); open('/applications');
    await screen.findByLabelText('Legal name'); type('Legal name', 'Corrected');
    fireEvent(document, new Event('visibilitychange')); expect(screen.queryByLabelText('Legal name')).toBeNull();
    expect((await screen.findByLabelText('Legal name') as HTMLInputElement).value).toBe('Corrected');
    await waitFor(() => expect(button('Refresh').disabled).toBe(false)); fireEvent.click(button('Refresh'));
    await waitFor(() => expect(button('Refresh').disabled).toBe(false));
    expect((screen.getByLabelText('Legal name') as HTMLInputElement).value).toBe('Corrected');
  });

  it.each([['Yes, withdraw', 'SUBMITTED'], ['Send again', 'CHANGES_REQUESTED']] as const)('keeps the page and the warning when "%s" and every reload fail', async (action, status) => {
    let down = false;
    new Server(applicant, ({ method, path }) => {
      if (method === 'POST') down = true;
      return down ? new Failure(500, 'PRIVATE_SERVER_ERROR') : path.includes(id) ? application(status) : page([application(status)]);
    });
    open('/applications'); fireEvent.click(await screen.findByRole('button', { name: 'Withdraw application' }));
    if (status === 'CHANGES_REQUESTED') { fireEvent.click(screen.getByLabelText(/details are made up/)); fireEvent.click(screen.getByLabelText(/details are complete/)); }
    fireEvent.click(button(action));
    expect(await screen.findByText(/could not confirm whether this was saved/, {}, { timeout: 5000 })).toBeTruthy();
    expect(screen.getAllByText(/may be out of date/)).toHaveLength(1);
    expect(screen.getByRole('heading', { name: 'Synthetic Books' })).toBeTruthy();
    expect(document.body.textContent).not.toContain('PRIVATE_SERVER_ERROR');
  }, 10000);

  it.each([
    ['registrationNumber', 'SIM-1234567'], ['registrationNumber', '202601012345'], ['registrationNumber', 'SIM-123456789'],
    ['contactEmail', 'owner@gmail.com'], ['contactEmail', 'owner@example.com.my'], ['contactEmail', 'owner@notexample.com'], ['contactEmail', ''],
    ['website', 'http://example.com'], ['website', 'https://example.com:8080'], ['website', 'https://kaipay.com'], ['website', 'javascript:alert(1)'],
    ['website', 'https://example.com/?q=1'], ['legalName', '   '], ['legalName', 'a\tb'], ['legalName', 'x'.repeat(101)], ['description', 'x'.repeat(201)], ['businessType', ''],
  ] as const)('refuses %s "%s"', (field, value) => {
    const good = { ...details, website: '', synthetic: true, complete: true };
    expect(validate(good)).toEqual({});
    expect(Object.keys(validate({ ...good, [field]: value }))).toEqual([field]);
  });
  it.each([['contactEmail', 'a.b+c@shop.example.org'], ['contactEmail', 'owner@books.test'], ['website', 'https://shop.books.example/a/b-c'], ['website', 'https://example.com']] as const)(
    'accepts %s "%s"', (field, value) => {
      expect(validate({ ...details, website: '', synthetic: true, complete: true, [field]: value })).toEqual({});
    });
});

describe('reviewing applications', () => {
  it('filters the queue from the address and links to each application', async () => {
    const server = new Server(reviewer, () => page([adminApplication('SUBMITTED', { registryCheck: 'NOT_FOUND' })])); open('/admin/applications?status=SUBMITTED');
    expect((await screen.findByRole('link', { name: 'Synthetic Books' })).getAttribute('href')).toBe(`/admin/applications/${id}`);
    expect(within(screen.getByRole('region', { name: 'Applications table' })).getByText('Not found')).toBeTruthy();
    expect((screen.getByLabelText('Status') as HTMLSelectElement).value).toBe('SUBMITTED');
    type('Status', 'PENDING_APPROVAL');
    await waitFor(() => expect(window.location.search).toBe('?status=PENDING_APPROVAL'));
    type('Status', ''); await waitFor(() => expect(window.location.search).toBe(''));
    await waitFor(() => expect(server.requests.map((request) => request.path)).toEqual(['?page=0&size=20&status=SUBMITTED', '?page=0&size=20&status=PENDING_APPROVAL', '?page=0&size=20']
      .map((query) => `/v1/admin/onboarding/applications${query}`)));
    expect(server.requests.every((request) => !request.headers.has('X-Merchant-Id'))).toBe(true);
  });

  it.each(['101', '-1', '1.5', 'abc'])('shows the first page when the address asks for page %s', async (asked) => {
    const server = new Server(reviewer, () => page([])); open(`/admin/applications?page=${asked}`);
    expect(await screen.findByText('No applications yet.')).toBeTruthy();
    expect(server.requests.map((request) => request.path)).toEqual(['/v1/admin/onboarding/applications?page=0&size=20']);
  });

  it('keeps the page number in the address and drops it with a new filter', async () => {
    const server = new Server(reviewer, () => page([adminApplication('SUBMITTED')], 21)); open('/admin/applications?page=1');
    await screen.findByText('21 applications · Page 2'); fireEvent.click(button('Previous'));
    await waitFor(() => expect(window.location.search).toBe('')); fireEvent.click(await screen.findByRole('button', { name: 'Next' }));
    await waitFor(() => expect(window.location.search).toBe('?page=1'));
    type('Status', 'SUBMITTED'); await waitFor(() => expect(window.location.search).toBe('?status=SUBMITTED'));
    await screen.findByText('21 applications · Page 1');
    expect(server.requests[0].path).toBe('/v1/admin/onboarding/applications?page=1&size=20');
    expect(server.requests.pop()!.path).toBe('/v1/admin/onboarding/applications?page=0&size=20&status=SUBMITTED');
  });

  it.each([
    ['SUBMITTED', ['Start review', 'Reject']], ['IN_REVIEW', ['Recommend approval', 'Request changes', 'Reject']],
    ['PENDING_APPROVAL', ['Approve', 'Request changes', 'Reject']], ['CHANGES_REQUESTED', ['Reject']], ['APPROVED', []], ['REJECTED', []], ['WITHDRAWN', []],
  ] as [ApplicationStatus, string[]][])('offers only what %s allows', async (status, expected) => {
    new Server(approver, () => adminApplication(status)); open(`/admin/applications/${id}`);
    await screen.findByRole('heading', { level: 1, name: 'Synthetic Books' });
    expect(within(screen.getByRole('main')).queryAllByRole('button').map((item) => item.textContent)).toEqual(expected);
  });

  it('reviews and recommends with the version it shows, then leaves the approval to someone else', async () => {
    let current = adminApplication('SUBMITTED', { version: 1 });
    const server = new Server(reviewer, ({ path }) => {
      if (path.endsWith('/start-review')) current = adminApplication('IN_REVIEW', { version: 2 });
      if (path.endsWith('/recommend')) current = adminApplication('PENDING_APPROVAL', { version: 3 });
      return current;
    });
    open(`/admin/applications/${id}`); fireEvent.click(await screen.findByRole('button', { name: 'Start review' }));
    fireEvent.click(await screen.findByRole('button', { name: 'Recommend approval' }));
    expect(await screen.findByText(/You recommended this application, so another administrator must approve it/)).toBeTruthy();
    expect(button('Approve').disabled).toBe(true); expect(button('Reject').disabled).toBe(false);
    expect(server.posts.map((request) => [request.path.split('/').pop(), request.body])).toEqual([['start-review', { version: 1 }], ['recommend', { version: 2 }]]);
    expect(server.posts.every((request) => request.headers.get('X-CSRF-TOKEN') === 'csrf')).toBe(true);
  });

  it('asks the second administrator before approving and sends no reason for a match', async () => {
    let current = adminApplication('PENDING_APPROVAL');
    const server = new Server(approver, ({ method }) => {
      if (method === 'POST') current = adminApplication('APPROVED', { version: 4, merchantId: merchant.id });
      return current;
    });
    open(`/admin/applications/${id}`); fireEvent.click(await screen.findByRole('button', { name: 'Approve' }));
    expect(server.posts).toHaveLength(0);
    expect(screen.getByText(/creates an active merchant/)).toBeTruthy(); expect(screen.queryByRole('combobox')).toBeNull();
    fireEvent.click(button('Confirm: Approve')); expect(await screen.findByText(merchant.id)).toBeTruthy();
    expect(server.posts.map((request) => [request.path, request.body])).toEqual([[`/v1/admin/onboarding/applications/${id}/approve`, { version: 3 }]]);
  });

  it.each([
    ['Approve', 'approve', 'NAME_VARIATION_ACCEPTED', ['NAME_VARIATION_ACCEPTED', 'REGISTRATION_CONFIRMED_MANUALLY']],
    ['Request changes', 'request-changes', 'BUSINESS_DETAILS_UNCLEAR', ['LEGAL_NAME_UNCLEAR', 'REGISTRATION_NUMBER_INCORRECT', 'BUSINESS_DETAILS_UNCLEAR']],
    ['Reject', 'reject', 'DUPLICATE_APPLICATION', ['REGISTRATION_NOT_VERIFIED', 'BUSINESS_NOT_SUPPORTED', 'DUPLICATE_APPLICATION']],
  ])('needs a fitting reason to %s without a registry match', async (label, action, reason, codes) => {
    const server = new Server(approver, () => adminApplication('PENDING_APPROVAL', { registryCheck: 'NAME_MISMATCH' }));
    open(`/admin/applications/${id}`); fireEvent.click(await screen.findByRole('button', { name: label }));
    const select = screen.getByRole('combobox') as HTMLSelectElement;
    expect(Array.from(select.options).map((option) => option.value)).toEqual(['', ...codes]);
    expect(button(`Confirm: ${label}`).disabled).toBe(true);
    fireEvent.change(select, { target: { value: reason } }); fireEvent.click(button(`Confirm: ${label}`));
    await waitFor(() => expect(server.posts.map((request) => [request.path.split('/').pop(), request.body])).toEqual([[action, { version: 3, reasonCode: reason }]]));
  });

  it('drops a chosen reason when another decision is opened', async () => {
    new Server(approver, () => adminApplication('IN_REVIEW')); open(`/admin/applications/${id}`);
    fireEvent.click(await screen.findByRole('button', { name: 'Reject' }));
    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'DUPLICATE_APPLICATION' } });
    fireEvent.click(button('Request changes'));
    expect((screen.getByRole('combobox') as HTMLSelectElement).value).toBe(''); expect(button('Confirm: Request changes').disabled).toBe(true);
    fireEvent.click(button('Cancel')); expect(screen.queryByRole('combobox')).toBeNull(); expect(document.activeElement).toBe(button('Request changes'));
  });

  it('reloads and starts over when somebody else changed the application first', async () => {
    let current = adminApplication('PENDING_APPROVAL');
    const server = new Server(approver, ({ method }) => {
      if (method === 'GET') return current;
      current = adminApplication('REJECTED', { version: 4, reasonCode: 'DUPLICATE_APPLICATION' });
      return new Failure(409, 'The application has changed since version 3. It is now REJECTED, version 4. Reload it and try again');
    });
    open(`/admin/applications/${id}`); fireEvent.click(await screen.findByRole('button', { name: 'Approve' })); fireEvent.click(button('Confirm: Approve'));
    expect((await screen.findByRole('alert')).textContent).toContain('has changed since version 3');
    await waitFor(() => expect(screen.queryByText('Decision')).toBeNull());
    expect(screen.getByText('This application is a duplicate')).toBeTruthy(); expect(server.posts).toHaveLength(1);
  });

  it.each([[500, 'PRIVATE_SERVER_ERROR'], [0, 'PRIVATE_NETWORK_ERROR']])('keeps the page and the warning when an approval and every reload fail with %s', async (status, message) => {
    let down = false;
    new Server(approver, ({ method }) => { if (method === 'POST') down = true; return down ? new Failure(status, message) : adminApplication('PENDING_APPROVAL'); });
    open(`/admin/applications/${id}`); fireEvent.click(await screen.findByRole('button', { name: 'Approve' })); fireEvent.click(button('Confirm: Approve'));
    expect(await screen.findByText(/could not confirm whether this was saved/, {}, { timeout: 5000 })).toBeTruthy();
    expect(screen.getByText(/may be out of date/)).toBeTruthy(); expect(screen.getByText('Details')).toBeTruthy();
    expect(document.body.textContent).not.toContain(message);
  }, 10000);

  it('shows a saved approval even when the reload after it fails', async () => {
    let down = false;
    new Server(approver, ({ method }) => {
      if (method === 'POST') { down = true; return adminApplication('APPROVED', { version: 4, merchantId: merchant.id }); }
      return down ? new Failure(500, 'PRIVATE_SERVER_ERROR') : adminApplication('PENDING_APPROVAL');
    });
    open(`/admin/applications/${id}`); fireEvent.click(await screen.findByRole('button', { name: 'Approve' })); fireEvent.click(button('Confirm: Approve'));
    expect(await screen.findByText(/may be out of date/, {}, { timeout: 5000 })).toBeTruthy();
    expect(screen.getByText(merchant.id)).toBeTruthy(); expect(screen.getByRole('status').textContent).toBe('Approved');
    expect(screen.queryByText(/could not confirm/)).toBeNull();
  }, 10000);

  it('warns about merchants with the same name and shows who did what', async () => {
    new Server(approver, () => adminApplication('PENDING_APPROVAL', { merchantsWithSameName: [other.id], history: [
      { status: 'SUBMITTED', registryCheck: 'NAME_MISMATCH', actor: { userId: applicant.id, username: 'applicant' }, createdAt: at },
      { status: 'CHANGES_REQUESTED', reasonCode: 'LEGAL_NAME_UNCLEAR', actor: { userId: reviewer.id, username: 'reviewer' }, createdAt: at }] }));
    open(`/admin/applications/${id}`); expect(await screen.findByText(other.id)).toBeTruthy();
    const [submitted, changes] = screen.getAllByRole('listitem').slice(-2).map((item) => item.textContent);
    expect(submitted).toMatch(/^Submitted by applicant.*Name mismatch/); expect(changes).toMatch(/^Changes requested by reviewer: The legal name is unclear/);
  });

  it('blocks every decision while one is being saved', async () => {
    const server = new Server(approver, ({ method }) => method === 'POST' ? undefined : adminApplication('SUBMITTED'));
    open(`/admin/applications/${id}`); fireEvent.click(await screen.findByRole('button', { name: 'Start review' }));
    await waitFor(() => expect(button('Start review').disabled && button('Reject').disabled).toBe(true));
    fireEvent.click(button('Start review')); expect(server.posts).toHaveLength(1);
  });
});

it.each([[applicant, '/admin/applications'], [applicant, `/admin/applications/${id}`], [reviewer, '/applications']] as const)(
  'keeps $username out of %s', async (user, path) => {
    const server = new Server(user, () => page([])); open(path);
    expect((await screen.findByRole('alert')).textContent).toContain('You do not have permission');
    expect(server.requests).toHaveLength(0);
  });
