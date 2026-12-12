import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import { MerchantProvider, useMerchant } from '../../context/MerchantContext';
import { DEV_MERCHANTS } from '../../config/devMerchants';
import { resetSessionTransport } from '../../api/fetchClient';
import { Payout, PayoutItem } from '../../models/payout';
import { PayoutsPage } from './PayoutsPage';

const merchantA = DEV_MERCHANTS[0].id;
const merchantB = DEV_MERCHANTS[1].id;
const payoutA = '60000000-0000-0000-0000-000000000001';
const payoutB = '60000000-0000-0000-0000-000000000002';
const failedPayout = '60000000-0000-0000-0000-000000000003';
const captured = '30000000-0000-0000-0000-000000000001';
const refunded = '30000000-0000-0000-0000-000000000002';
const clients: QueryClient[] = [];

function payout(payoutId = payoutA, overrides: Partial<Payout> = {}): Payout {
  return { payoutId, merchantId: merchantA, status: 'PENDING', amountCents: 11651, currency: 'MYR', itemCount: 3,
    cutoffExclusive: '2026-12-08T16:00:00Z', createdAt: '2026-12-08T16:05:00Z', completedAt: null, ...overrides };
}
const items: PayoutItem[] = [
  { journalId: 'j1', sourceType: 'PAYMENT_CAPTURE', amountCents: 9680, currency: 'MYR', postedAt: '2026-12-08T01:00:00Z', paymentId: captured },
  { journalId: 'j2', sourceType: 'PAYMENT_REFUND', amountCents: -2913, currency: 'MYR', postedAt: '2026-12-08T02:00:00Z', paymentId: refunded, refundId: 'r1' },
  { journalId: 'j3', sourceType: 'SETTLEMENT', amountCents: 4884, currency: 'MYR', postedAt: '2026-12-08T03:00:00Z', returnedPayoutId: failedPayout },
];
function page<T>(content: T[], number = 0, last = true) {
  return { content, totalElements: last ? content.length : 21, totalPages: last ? 1 : 2, size: 20, number, first: !number, last, empty: !content.length };
}
function response(data: unknown, status = 200) {
  return new Response(JSON.stringify(status < 400 ? { data } : { message: data }), { status, headers: { 'Content-Type': 'application/json' } });
}
interface Request { path: string; merchant: string | null; method: string; signal?: AbortSignal | null; resolve: (response: Response) => void }
/** Answers every request from the given function; undefined leaves the request open. */
function serve(answer: (request: Request) => unknown) {
  const requests: Request[] = [];
  vi.stubGlobal('fetch', vi.fn((input: RequestInfo | URL, init?: RequestInit) => new Promise<Response>((resolve) => {
    const request: Request = { path: String(input), merchant: new Headers(init?.headers).get('X-Merchant-Id'), method: init?.method || 'GET', signal: init?.signal, resolve };
    requests.push(request);
    const data = answer(request);
    if (data !== undefined) resolve(response(data));
  })));
  return requests;
}
const standard = ({ path }: Request) => path.includes('/items') ? page(items) : path.includes(payoutA) ? payout() : page([payout()]);
function SwitchMerchant() { const { setActiveMerchant } = useMerchant(); return <button onClick={() => setActiveMerchant(DEV_MERCHANTS[1])}>Switch merchant B</button>; }
function mount(admin = false) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: Infinity, staleTime: 30000 } } }); clients.push(client);
  return render(<QueryClientProvider client={client}><MerchantProvider memberships={DEV_MERCHANTS}>
    <MemoryRouter><SwitchMerchant /><PayoutsPage admin={admin} /></MemoryRouter>
  </MerchantProvider></QueryClientProvider>);
}
afterEach(() => { cleanup(); clients.splice(0).forEach((client) => client.clear()); resetSessionTransport(); vi.unstubAllGlobals(); });

describe('simulated payouts', () => {
  it('shows a statement whose lines link to payments, with no financial action', async () => {
    const requests = serve(standard); mount();
    expect(screen.getByText(/No bank transfer and no real money/)).toBeTruthy();
    fireEvent.click(await screen.findByRole('button', { name: `View payout ${payoutA}` }));
    expect(await screen.findByText(/simulated transfer not complete/)).toBeTruthy();
    const table = await screen.findByRole('region', { name: 'Payout items table' });
    const rows = within(table).getAllByRole('row').slice(1);
    expect(rows.map((row) => row.textContent)).toEqual([
      expect.stringMatching(/^Captured payment.*RM.96\.80$/), expect.stringMatching(/^Refund of payment.*-.*29\.13$/),
      expect.stringMatching(/^Returned from a failed payout.*RM.48\.84$/)]);
    expect(within(rows[0]).getByRole('link').getAttribute('href')).toBe(`/payments/${captured}`);
    expect(within(rows[1]).getByRole('link').getAttribute('href')).toBe(`/payments/${refunded}`);
    expect(within(rows[2]).queryByRole('link')).toBeNull();
    expect(rows[2].textContent).toContain(failedPayout);
    expect(screen.getAllByRole('button').map((button) => button.textContent)).toEqual(['Switch merchant B', 'Refresh', 'View',
      'Previous payouts', 'Next payouts', 'Close statement', 'Previous items', 'Next items']);
    expect(requests.every((request) => request.method === 'GET' && request.merchant === merchantA)).toBe(true);
    fireEvent.click(screen.getByRole('button', { name: 'Close statement' }));
    expect(screen.queryByText('Payout statement')).toBeNull();
  });

  it.each([['PAID', /simulated transfer is complete/], ['FAILED', /went back to the balance/]] as const)('explains a %s payout in words', async (status, meaning) => {
    const completed = payout(payoutA, { status, completedAt: '2026-12-08T17:00:00Z' });
    serve(({ path }) => path.includes('/items') ? page(items) : path.includes(payoutA) ? completed : page([completed])); mount();
    fireEvent.click(await screen.findByRole('button', { name: `View payout ${payoutA}` }));
    expect(await screen.findByText(meaning)).toBeTruthy();
    expect(screen.getAllByText(status)).toHaveLength(2);
  });

  it('pages payouts and items on the server and closes the statement when the list moves', async () => {
    const requests = serve(({ path }) => path.includes('/items') ? page(items, path.includes('page=1') ? 1 : 0, path.includes('page=1'))
      : path.includes(payoutA) ? payout() : page([payout()], path.includes('page=1') ? 1 : 0, path.includes('page=1')));
    mount(); fireEvent.click(await screen.findByRole('button', { name: `View payout ${payoutA}` }));
    fireEvent.click(await screen.findByRole('button', { name: 'Next items' }));
    await waitFor(() => expect(requests.some((request) => request.path === `/v1/payouts/${payoutA}/items?page=1&size=100`)).toBe(true));
    fireEvent.click(screen.getByRole('button', { name: 'Next payouts' }));
    expect(screen.queryByText('Payout statement')).toBeNull();
    await waitFor(() => expect(requests.some((request) => request.path === '/v1/payouts?page=1&size=20')).toBe(true));
  });

  it('refreshes the open statement together with the list', async () => {
    let current = payout();
    serve(({ path }) => path.includes('/items') ? page(items) : path.includes(payoutA) ? current : page([current])); mount();
    fireEvent.click(await screen.findByRole('button', { name: `View payout ${payoutA}` }));
    expect(await screen.findByText(/simulated transfer not complete/)).toBeTruthy();
    current = payout(payoutA, { status: 'PAID', completedAt: '2026-12-08T17:00:00Z' });
    fireEvent.click(screen.getByRole('button', { name: 'Refresh' }));
    await waitFor(() => expect(screen.getAllByText('PAID')).toHaveLength(2));
    expect(screen.queryByText('PENDING')).toBeNull();
  });

  it('drops the previous merchant statement and late responses when switching merchant', async () => {
    const requests = serve((request) => request.merchant === merchantB ? page([payout(payoutB, { merchantId: merchantB })])
      : request.path.includes(payoutA) ? undefined : page([payout()]));
    const { container } = mount(); fireEvent.click(await screen.findByRole('button', { name: `View payout ${payoutA}` }));
    await waitFor(() => expect(requests.filter((request) => request.path.includes(payoutA))).toHaveLength(2));
    const old = requests.filter((request) => request.path.includes(payoutA));
    fireEvent.click(screen.getByRole('button', { name: 'Switch merchant B' }));
    await screen.findByRole('button', { name: `View payout ${payoutB}` });
    expect(old.every((request) => request.signal?.aborted)).toBe(true);
    await act(async () => old.forEach((request) => request.resolve(response(request.path.includes('/items') ? page(items) : payout()))));
    expect(container.innerHTML).not.toContain(payoutA); expect(container.innerHTML).not.toContain(captured);
    expect(screen.queryByText('Payout statement')).toBeNull();
  });

  it('asks an operator for one merchant and links to no merchant page', async () => {
    const requests = serve(standard); const { container } = mount(true);
    expect(requests).toHaveLength(0);
    fireEvent.change(screen.getByLabelText('Merchant UUID'), { target: { value: merchantA } });
    fireEvent.click(screen.getByRole('button', { name: 'View payouts' }));
    fireEvent.click(await screen.findByRole('button', { name: `View payout ${payoutA}` }));
    expect(await screen.findByText(captured)).toBeTruthy();
    expect(screen.queryByRole('link')).toBeNull();
    expect(requests.every((request) => request.path.startsWith('/v1/admin/payouts') && request.path.includes(`merchantId=${merchantA}`) && !request.merchant)).toBe(true);
    fireEvent.change(screen.getByLabelText('Merchant UUID'), { target: { value: merchantB } });
    expect(container.innerHTML).not.toContain(payoutA);
  });

  it('shows an empty history and a safe error', async () => {
    serve(() => page([])); mount(); expect(await screen.findByText('No payouts yet.')).toBeTruthy(); cleanup();
    vi.stubGlobal('fetch', vi.fn(() => Promise.resolve(response('PRIVATE_SERVER_ERROR', 500))));
    const { container } = mount(); expect((await screen.findByRole('alert')).textContent).toBe('Payouts could not be loaded.');
    expect(container.innerHTML).not.toContain('PRIVATE_SERVER_ERROR');
  });
});
