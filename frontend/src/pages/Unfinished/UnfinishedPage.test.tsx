import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App } from '../../App';
import { resetSessionTransport } from '../../api/fetchClient';
import { SessionUser } from '../../context/AuthContext';
import { UnfinishedPayment } from '../../models/unfinished';
import { formatDate } from '../../utils/formatters';

const admin: SessionUser = { id: 'user-admin', username: 'first.admin', roles: ['ADMIN'], merchants: [] };
const merchant: SessionUser = { id: 'user-merchant', username: 'shop', roles: ['MERCHANT'], merchants: [] };
const future = new Date(Date.now() + 3_600_000).toISOString();

function payment(overrides: Partial<UnfinishedPayment> = {}): UnfinishedPayment {
  return { paymentId: '30000000-0000-0000-0000-000000000001', merchantId: '10000000-0000-0000-0000-000000000001', status: 'PROCESSING',
    createdAt: '2026-12-25T01:00:00Z', answer: 'UNRESOLVED', timesAsked: 2, timesSentAgain: 0, sentAgainAt: null,
    next: 'SEND_AGAIN', nextAt: future, ...overrides };
}
function page(content: UnfinishedPayment[], overrides = {}) {
  return { content, totalElements: content.length, totalPages: 1, size: 20, number: 0, first: true, last: true, empty: !content.length, ...overrides };
}

let requests: string[];
/** Answers the session routes itself. A null answer breaks the connection. */
function serve(user: SessionUser, answer: (path: string) => unknown) {
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
    const path = String(input);
    const reply = (data: unknown) => new Response(JSON.stringify({ data }), { status: 200 });
    if (path === '/v1/auth/csrf') return reply({ token: 'csrf', headerName: 'X-CSRF-TOKEN' });
    if (path === '/v1/auth/me') return reply(user);
    requests.push(path);
    const data = path.startsWith('/v1/events/unfinished') ? answer(path) : page([]);
    if (data === null) throw new TypeError('Failed to fetch');
    return reply(data);
  }));
}
function open(path: string) {
  window.history.replaceState({}, '', path);
  render(<App />);
}

beforeEach(() => { requests = []; resetSessionTransport(); });
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

describe('unfinished payments', () => {
  it('shows what is known about each payment, and offers nothing to press', async () => {
    serve(admin, () => page([payment({ timesSentAgain: 2, sentAgainAt: '2026-12-25T02:00:00Z' })]));
    open('/events/unfinished');
    const table = await screen.findByRole('region', { name: 'Unfinished payments table' });
    expect(table.textContent).toContain('PROCESSING');
    expect(table.textContent).toContain('No answer, asked 2 times');
    expect(table.textContent).toContain(`2 timeslast ${formatDate('2026-12-25T02:00:00Z')}`);
    expect(table.textContent).toContain(`If it is still unfinished, its event is sent again after ${formatDate(future)}.`);
    expect(within(table).getAllByRole('button').map((button) => button.getAttribute('aria-label'))).toEqual([
      'Copy the payment ID 30000000-0000-0000-0000-000000000001', 'Copy the merchant ID 10000000-0000-0000-0000-000000000001']);
    expect(requests).toEqual(['/v1/events/unfinished?page=0&size=20']);
  });

  it.each<[Partial<UnfinishedPayment>, string]>([
    [{ next: 'IN_OUTBOX', nextAt: null }, 'Its event is waiting to be sent.'],
    [{ next: 'SEND_AGAIN', nextAt: '2026-12-25T01:10:00Z' }, 'Its event is due to be sent again. If many are due, this can take a while.'],
    [{ next: 'NO_ANSWER', nextAt: null }, 'No further try. The simulated provider was asked at least three times and never answered. That is not a refusal.'],
    [{ next: 'TOO_OLD', nextAt: null }, 'No further try. There is no answer, and KaiPay asks again only within 24 hours.'],
    [{ next: 'USED_UP', nextAt: null }, 'No further try. Its event was sent again as often as allowed.'],
    [{ next: 'SWITCHED_OFF', nextAt: null }, 'No further try. Sending events again is switched off.'],
    [{ next: 'UNCLEAR_RECORD', nextAt: null }, 'No further try. Its records are from an old version, or contradict each other.'],
    [{ next: 'NO_EVENT', nextAt: null }, 'No further try. Its event is missing or incomplete, or was given up before Kafka.'],
  ])('explains what happens next: %o', async (state, text) => {
    vi.setSystemTime(new Date('2026-12-25T03:00:00Z'));
    try {
      serve(admin, () => page([payment(state)]));
      open('/events/unfinished');
      const row = (await screen.findByText('PROCESSING')).closest('tr')!;
      expect(row.lastElementChild!.textContent).toBe(text);
    } finally { vi.useRealTimers(); }
  });

  it('pages through a long list and keeps the page in the address', async () => {
    serve(admin, (path) => page([payment()], { totalElements: 21, last: path.includes('page=1') }));
    open('/events/unfinished');
    fireEvent.click(await screen.findByRole('button', { name: 'Next' }));
    await waitFor(() => expect(requests).toContain('/v1/events/unfinished?page=1&size=20'));
    expect(window.location.search).toBe('?page=1');
    expect(await screen.findByText(/21 payments/)).toBeTruthy();
  });

  it('tells an empty list from a failed one', async () => {
    let broken = true;
    serve(admin, () => broken ? null : page([]));
    open('/events/unfinished');
    // A failed request is repeated once first.
    expect((await screen.findByRole('alert', {}, { timeout: 5000 })).textContent).toBe('Unfinished payments could not be loaded.');
    broken = false;
    fireEvent.click(screen.getByRole('button', { name: 'Refresh' }));
    expect(await screen.findByText('Every payment has a final result.')).toBeTruthy();
  });

  it('is only for administrators', async () => {
    serve(merchant, () => page([payment()]));
    open('/events/unfinished');
    expect((await screen.findByRole('alert')).textContent).toBe('You do not have permission to view this page.');
    expect(screen.queryByRole('link', { name: 'Unfinished payments' })).toBeNull();
    expect(requests.filter((path) => path.startsWith('/v1/events'))).toEqual([]);
  });
});
