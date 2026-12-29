import { ReactNode, useState } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { MerchantProvider, useMerchant } from '../../context/MerchantContext';
import { SentRefund, SentRefundsContext } from '../../context/SentRefundsContext';
import { resetSessionTransport, setCsrfToken } from '../../api/fetchClient';
import { DEV_MERCHANTS } from '../../config/devMerchants';
import { Payment, PaymentStatus } from '../../models/payment';
import { Refund } from '../../models/refund';
import { PaymentDetailsPage } from './PaymentDetailsPage';

const merchantA = DEV_MERCHANTS[0].id;
const merchantB = DEV_MERCHANTS[1].id;
const paymentId = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';
const paymentPath = `/v1/payments/${paymentId}`;
const storageKey = 'kaipay_active_merchant_id';

function payment(status: PaymentStatus = 'CAPTURED'): Payment {
  return {
    id: paymentId, merchantId: merchantA, customerId: 'customer-only-A',
    amountCents: 10000, currency: 'MYR', status, idempotencyKey: 'payment-key-A',
    metadata: { owner: 'private-metadata-A' }, version: 1,
    createdAt: '2026-10-13T12:00:00Z', updatedAt: '2026-10-13T12:00:00Z',
  };
}

function refund(): Refund {
  return {
    id: 'rrrrrrrr-rrrr-rrrr-rrrr-rrrrrrrrrrrr', paymentId, merchantId: merchantA,
    amountCents: 1000, currency: 'MYR', status: 'COMPLETED', reason: 'refund-only-A',
    idempotencyKey: 'refund-key-A', createdAt: '2026-10-13T12:01:00Z',
  };
}

function response(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(status < 400 ? { data } : { message: data }), {
    status, headers: { 'Content-Type': 'application/json' },
  });
}

interface RequestRecord {
  path: string;
  method: string;
  merchant: string | null;
  headers: Headers;
  body: unknown;
  resolve: (value: Response) => void;
}

class HttpFixture {
  requests: RequestRecord[] = [];
  status: PaymentStatus = 'CAPTURED';
  /** The server raises it when the payment itself changes. A second partial refund changes nothing in it. */
  version = 1;
  currency = 'MYR';
  refunds: Refund[] = [refund()];
  idempotencyKey = 'payment-key-A';
  deliveries: unknown[] = [];
  hold: (request: RequestRecord) => boolean = () => false;
  /** The status of a request that the server refuses or cannot answer. */
  fail: (request: RequestRecord) => number | undefined = () => undefined;

  constructor() {
    vi.stubGlobal('fetch', vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
      const headers = new Headers(init?.headers);
      return new Promise<Response>((resolve) => {
        const request = {
          path: String(input), method: init?.method || 'GET',
          merchant: headers.get('X-Merchant-Id'), headers,
          body: init?.body ? JSON.parse(String(init.body)) : undefined, resolve,
        };
        this.requests.push(request);
        if (this.hold(request)) return;
        const failure = this.fail(request);
        if (failure) {
          resolve(response('KaiPay is busy', failure));
        } else if (request.path.startsWith('/v1/events/dlt')) {
          resolve(response({ content: [] }));
        } else if (request.method === 'GET' && request.merchant === merchantB) {
          resolve(response('The payment belongs to another merchant', 404));
        } else if (request.method === 'GET' && request.path === paymentPath) {
          resolve(response({ ...payment(this.status), version: this.version, currency: this.currency, idempotencyKey: this.idempotencyKey }));
        } else if (request.method === 'GET' && request.path === `${paymentPath}/refunds`) {
          resolve(response(this.refunds));
        } else if (request.method === 'GET' && request.path.startsWith('/v1/webhooks/deliveries?')) {
          resolve(response({ content: this.deliveries }));
        } else {
          throw new Error(`Unexpected HTTP request: ${request.method} ${request.path}`);
        }
      });
    }));
  }

  matching(path: string, method = 'GET', merchant = merchantA) {
    return this.requests.filter((request) =>
      request.path === path && request.method === method && request.merchant === merchant);
  }
}

function MerchantSwitch() {
  const { setActiveMerchant } = useMerchant();
  return <div>{DEV_MERCHANTS.map((merchant, index) =>
    <button key={merchant.id} onClick={() => setActiveMerchant(merchant)}>
      Switch merchant {index === 0 ? 'A' : 'B'}
    </button>)}</div>;
}

/** As App keeps them, outside of the pages. */
function KeepSentRefunds({ children }: { children: ReactNode }) {
  const [refunds, change] = useState<SentRefund[]>([]);
  return <SentRefundsContext.Provider value={{ refunds, change }}>{children}</SentRefundsContext.Provider>;
}

const clients: QueryClient[] = [];
function mount(retry = 0) {
  const client = new QueryClient({ defaultOptions: {
    queries: { retry, retryDelay: 0, staleTime: 30000, gcTime: Infinity, refetchOnWindowFocus: false },
    mutations: { retry: false },
  } });
  clients.push(client);
  render(<KeepSentRefunds><QueryClientProvider client={client}>
    <MerchantProvider memberships={DEV_MERCHANTS}>
      <MemoryRouter initialEntries={[`/payments/${paymentId}`]}>
        <MerchantSwitch />
        <Routes><Route path="/payments/:id" element={<PaymentDetailsPage />} /></Routes>
      </MemoryRouter>
    </MerchantProvider>
  </QueryClientProvider></KeepSentRefunds>);
  return client;
}

function switchMerchant(name: 'A' | 'B') {
  fireEvent.click(screen.getByRole('button', { name: `Switch merchant ${name}` }));
}

type Action = 'capture' | 'refund';
function openAction(action: Action) {
  const label = action === 'capture' ? 'Capture Funds' : 'Issue Refund';
  fireEvent.click(screen.getAllByRole('button', { name: label })[0]);
}
function keyInput(action: Action) {
  return screen.getByLabelText(action === 'capture' ?
    'Idempotency Key (Generated Header)' : 'Idempotency Key') as HTMLInputElement;
}
function enterAction(action: Action, key: string, reason = '  customer requested A refund  ') {
  fireEvent.change(keyInput(action), { target: { value: key } });
  if (action === 'refund') {
    fireEvent.change(screen.getByRole('spinbutton'), { target: { value: '25.00' } });
    fireEvent.change(screen.getByLabelText('Refund Reason (Optional)'), { target: { value: reason } });
  }
}
function submitAction(action: Action) {
  fireEvent.click(screen.getByRole('button', {
    name: action === 'capture' ? 'Confirm & Capture' : 'Process Refund',
  }));
}
function actionPath(action: Action) {
  return `${paymentPath}/${action === 'capture' ? 'capture' : 'refunds'}`;
}
/** The refund dialog. No key means a new one. */
function expectRefundForm(key: string | null, amount: string, reason: string) {
  if (key) expect(keyInput('refund').value).toBe(key);
  else expect(keyInput('refund').value).toMatch(/^key-[0-9a-f-]{36}$/);
  expect((screen.getByRole('spinbutton') as HTMLInputElement).value).toBe(amount);
  expect((screen.getByLabelText('Refund Reason (Optional)') as HTMLInputElement).value).toBe(reason);
  expect(screen.queryAllByText(/It is not known yet whether this refund was made/)).toHaveLength(key ? 1 : 0);
}
function newRefund(): Refund {
  return { ...refund(), id: 'new-refund-current', amountCents: 2500, reason: 'new-refund-current' };
}
function relatedKey(family: string, merchant: string) {
  return family === 'payments' ? [family, merchant, 'recent'] :
    family === 'ledger-journals' ? [family, merchant, 0, 20] : [family, merchant];
}
function seedRelatedCaches(client: QueryClient) {
  const families = ['payments', 'ledger-balance', 'ledger-journals', 'ledger-journals-summary'];
  for (const merchant of [merchantA, merchantB]) {
    for (const family of families) client.setQueryData(relatedKey(family, merchant), { marker: merchant });
    client.setQueryData(['payments', merchant, 0, 20, ''], { marker: merchant });
    for (const family of ['payment', 'payment-refunds']) {
      client.setQueryData([family, merchant, 'other-payment'], { marker: merchant });
    }
  }
  client.setQueryData(['dlt-events', 0, 20, ''], { content: [] });
  return families;
}
/** After a failure too: it may be only the answer that got lost. */
function expectRelatedInvalidation(client: QueryClient, families: string[]) {
  for (const family of families) {
    expect(client.getQueryState(relatedKey(family, merchantA))?.isInvalidated).toBe(true);
    expect(client.getQueryState(relatedKey(family, merchantB))?.isInvalidated).toBe(false);
    expect(client.getQueryData(relatedKey(family, merchantB))).toEqual({ marker: merchantB });
  }
  for (const merchant of [merchantA, merchantB]) {
    expect(client.getQueryState(['payments', merchant, 0, 20, ''])?.isInvalidated)
      .toBe(merchant === merchantA);
    for (const family of ['payment', 'payment-refunds']) {
      expect(client.getQueryState([family, merchant, 'other-payment'])?.isInvalidated).toBe(false);
      expect(client.getQueryData([family, merchant, 'other-payment'])).toEqual({ marker: merchant });
    }
  }
  expect(client.getQueryState(['dlt-events', 0, 20, ''])?.isInvalidated).toBe(false);
}

async function completeMutation(client: QueryClient, request: RequestRecord, result: Response) {
  await act(async () => { request.resolve(result); });
  await waitFor(() => expect(client.getMutationCache().getAll()[0].state.status).not.toBe('pending'));
}

beforeEach(() => { resetSessionTransport(); setCsrfToken({ token: 'fixture-csrf', headerName: 'X-CSRF-TOKEN' }); localStorage.clear(); localStorage.setItem(storageKey, merchantA); });
afterEach(() => { cleanup(); clients.splice(0).forEach((client) => client.clear()); });

describe('merchant-scoped payment details', () => {
  it('shows B scoped 404 without A details and restores the separate terminal A cache on A -> B -> A', async () => {
    const http = new HttpFixture();
    const client = mount();
    await screen.findByText('refund-only-A');
    expect(screen.getByText(/private-metadata-A/)).toBeTruthy();
    switchMerchant('B');
    expect(screen.queryByText(/private-metadata-A/)).toBeNull();
    expect(screen.queryByText('refund-only-A')).toBeNull();
    expect(screen.queryByRole('button', { name: 'Issue Refund' })).toBeNull();
    await screen.findByText('Payment Not Found');
    expect(http.matching(paymentPath, 'GET', merchantB)).toHaveLength(1);
    expect(http.matching(`${paymentPath}/refunds`, 'GET', merchantB)).toHaveLength(1);
    expect(client.getQueryData(['payment', merchantB, paymentId])).toBeUndefined();
    expect(client.getQueryData(['payment-refunds', merchantB, paymentId])).toBeUndefined();
    switchMerchant('A');
    await screen.findByText('refund-only-A');
    expect(client.getQueryData(['payment', merchantA, paymentId])).toEqual(payment());
    expect(client.getQueryData(['payment-refunds', merchantA, paymentId])).toEqual([refund()]);
    expect(http.matching(paymentPath)).toHaveLength(1);
    expect(http.matching(`${paymentPath}/refunds`)).toHaveLength(1);
  });

  it.each(['payment', 'refunds'] as const)('keeps delayed A %s GET results in A cache after switching to B', async (resource) => {
    const http = new HttpFixture();
    const path = resource === 'payment' ? paymentPath : `${paymentPath}/refunds`;
    http.hold = (request) => request.path === path && request.merchant === merchantA;
    const client = mount();
    await waitFor(() => expect(http.matching(path)).toHaveLength(1));
    const delayed = http.matching(path)[0];
    switchMerchant('B');
    await screen.findByText('Payment Not Found');
    expect(localStorage.getItem(storageKey)).toBe(merchantA); // Selection is now memory-only.
    await act(async () => { delayed.resolve(response(resource === 'payment' ? payment() : [refund()])); });
    await waitFor(() => expect(client.getQueryData([
      resource === 'payment' ? 'payment' : 'payment-refunds', merchantA, paymentId,
    ])).toEqual(resource === 'payment' ? payment() : [refund()]));
    expect(screen.getByText('Payment Not Found')).toBeTruthy();
    expect(screen.queryByText(/private-metadata-A/)).toBeNull();
    expect(screen.queryByText('refund-only-A')).toBeNull();
    expect(client.getQueryData(['payment', merchantB, paymentId])).toBeUndefined();
    expect(client.getQueryData(['payment-refunds', merchantB, paymentId])).toBeUndefined();
    switchMerchant('A');
    await screen.findByText('refund-only-A');
    expect(http.matching(path)).toHaveLength(1);
  });

  it('uses captured merchant headers on detail/refund refetch even when localStorage changes independently', async () => {
    const http = new HttpFixture();
    const client = mount();
    await screen.findByText('refund-only-A');
    localStorage.setItem(storageKey, merchantB);
    await act(async () => {
      await client.refetchQueries({ queryKey: ['payment', merchantA, paymentId], exact: true });
      await client.refetchQueries({ queryKey: ['payment-refunds', merchantA, paymentId], exact: true });
    });
    expect(http.matching(paymentPath)).toHaveLength(2);
    expect(http.matching(`${paymentPath}/refunds`)).toHaveLength(2);
    expect(http.matching(paymentPath, 'GET', merchantB)).toHaveLength(0);
    expect(http.matching(`${paymentPath}/refunds`, 'GET', merchantB)).toHaveLength(0);
    expect(screen.getByText('refund-only-A')).toBeTruthy();
  });

  it.each(['payment', 'refunds'] as const)('retains A identity when a failed %s GET retries after localStorage changes', async (resource) => {
    const http = new HttpFixture();
    const path = resource === 'payment' ? paymentPath : `${paymentPath}/refunds`;
    http.hold = (request) => request.path === path && request.merchant === merchantA;
    const client = mount(1);
    await waitFor(() => expect(http.matching(path)).toHaveLength(1));
    localStorage.setItem(storageKey, merchantB);
    await act(async () => { http.matching(path)[0].resolve(response('temporary server failure', 500)); });
    await waitFor(() => expect(http.matching(path)).toHaveLength(2));
    expect(http.matching(path, 'GET', merchantB)).toHaveLength(0);
    await act(async () => {
      http.matching(path)[1].resolve(response(resource === 'payment' ? payment() : [refund()]));
    });
    await screen.findByText('refund-only-A');
    expect(client.getQueryData([
      resource === 'payment' ? 'payment' : 'payment-refunds', merchantA, paymentId,
    ])).toEqual(resource === 'payment' ? payment() : [refund()]);
    switchMerchant('B');
    await screen.findByText('Payment Not Found');
    expect(screen.queryByText(/private-metadata-A/)).toBeNull();
    expect(client.getQueryData(['payment', merchantB, paymentId])).toBeUndefined();
    expect(client.getQueryData(['payment-refunds', merchantB, paymentId])).toBeUndefined();
  });

  describe.each(['capture', 'refund'] as const)('%s mutation', (action) => {
    it('announces its confirmation dialog, permits Escape before submission and retains pending confirmation', async () => {
      const http = new HttpFixture();
      http.status = action === 'capture' ? 'AUTHORIZED' : 'CAPTURED';
      http.hold = (request) => request.method === 'POST';
      mount(); await screen.findByText(/private-metadata-A/);
      openAction(action);
      const name = action === 'capture' ? 'Capture Payment Funds' : 'Issue Payment Refund';
      const dialog = screen.getByRole('dialog', { name });
      expect(document.activeElement).toBe(dialog);
      fireEvent.keyDown(dialog, { key: 'Escape' });
      expect(screen.queryByRole('dialog')).toBeNull();
      expect(http.matching(actionPath(action), 'POST')).toHaveLength(0);
      openAction(action); enterAction(action, 'keyboard-confirmation'); submitAction(action);
      await waitFor(() => expect(http.matching(actionPath(action), 'POST')).toHaveLength(1));
      fireEvent.keyDown(screen.getByRole('dialog', { name }), { key: 'Escape' });
      expect(screen.getByRole('dialog', { name })).toBeTruthy();
      expect(http.matching(actionPath(action), 'POST')).toHaveLength(1);
    });

    it.each([
      { outcome: 'success', returnToA: false }, { outcome: 'error', returnToA: false },
      { outcome: 'success', returnToA: true }, { outcome: 'error', returnToA: true },
    ])('isolates delayed $outcome after merchant switching (return to A: $returnToA)', async ({ outcome, returnToA }) => {
      const http = new HttpFixture();
      http.status = action === 'capture' ? 'AUTHORIZED' : 'CAPTURED';
      http.hold = (request) => request.method === 'POST';
      const client = mount();
      const families = seedRelatedCaches(client);
      await screen.findByText(/private-metadata-A/);
      await screen.findByText('refund-only-A');
      openAction(action);
      enterAction(action, `old-${action}-key`);
      // Context remains A: the mutable storage fallback must not redirect this submission to B.
      localStorage.setItem(storageKey, merchantB);
      submitAction(action);
      await waitFor(() => expect(http.matching(actionPath(action), 'POST')).toHaveLength(1));
      const pending = http.matching(actionPath(action), 'POST')[0];
      expect(pending.headers.get('Idempotency-Key')).toBe(`old-${action}-key`);
      if (action === 'refund') expect(pending.body).toEqual({ amountCents: 2500, reason: 'customer requested A refund' });
      expect(http.matching(actionPath(action), 'POST', merchantB)).toHaveLength(0);

      switchMerchant('B');
      expect(screen.queryByText(action === 'capture' ? 'Capture Payment Funds' : 'Issue Payment Refund')).toBeNull();
      await screen.findByText('Payment Not Found');
      if (returnToA) {
        switchMerchant('A');
        await screen.findByText('refund-only-A');
        expect(screen.queryByText(action === 'capture' ? 'Capture Payment Funds' : 'Issue Payment Refund')).toBeNull();
        // A second refund with a new key, while nobody knows how the first one ends, could refund twice.
        if (action === 'refund') expect(screen.queryByRole('button', { name: 'Issue Refund' })).toBeNull();
        else {
          openAction(action);
          expect(keyInput(action).value).not.toBe(`old-${action}-key`);
          enterAction(action, `fresh-${action}-key`, 'fresh visit');
        }
      }
      // The server has the refund now, so that much less is left to refund.
      if (action === 'refund' && outcome === 'success') http.refunds = [refund(), newRefund()];
      const resend = action === 'refund' && outcome === 'error';
      await completeMutation(client, pending, outcome === 'success' ?
        response(action === 'capture' ? payment('CAPTURED') : newRefund()) :
        response(`late-${action}-error`, 409));
      expect(screen.queryByText('Action Completed:')).toBeNull();
      expect(screen.queryByText(`late-${action}-error`)).toBeNull();
      expectRelatedInvalidation(client, families);
      expect(client.getQueryData(['payment', merchantB, paymentId])).toBeUndefined();
      expect(client.getQueryData(['payment-refunds', merchantB, paymentId])).toBeUndefined();
      if (returnToA && action === 'refund') {
        await screen.findAllByRole('button', { name: 'Issue Refund' });
        if (!resend) await screen.findByText('new-refund-current');
        openAction(action);
        expectRefundForm(resend ? `old-${action}-key` : null, resend ? '25.00' : '65.00', resend ? 'customer requested A refund' : '');
      } else if (returnToA) {
        expect(keyInput(action).value).toBe(`fresh-${action}-key`);
      } else {
        expect(screen.getByText('Payment Not Found')).toBeTruthy();
        for (const family of ['payment', 'payment-refunds']) {
          expect(client.getQueryState([family, merchantA, paymentId])?.isInvalidated).toBe(true);
        }
        switchMerchant('A');
        await screen.findByText('refund-only-A');
        expect(screen.queryByText('Action Completed:')).toBeNull();
        expect(screen.queryByText(action === 'capture' ? 'Capture Payment Funds' : 'Issue Payment Refund')).toBeNull();
        openAction(action);
        // Nobody knows whether the server made the refund, so only the same one can be sent.
        if (resend) expectRefundForm(`old-${action}-key`, '25.00', 'customer requested A refund');
        else expect(keyInput(action).value).not.toBe(`old-${action}-key`);
        expect(screen.queryByText(`late-${action}-error`)).toBeNull();
      }
    });

    it('preserves current-merchant success behavior and invalidates only its affected caches', async () => {
      const http = new HttpFixture();
      http.status = action === 'capture' ? 'AUTHORIZED' : 'CAPTURED';
      http.hold = (request) => request.method === 'POST';
      const client = mount();
      const families = seedRelatedCaches(client);
      await screen.findByText('refund-only-A');
      openAction(action);
      enterAction(action, `current-${action}-key`);
      submitAction(action);
      await waitFor(() => expect(http.matching(actionPath(action), 'POST')).toHaveLength(1));
      http.status = action === 'capture' ? 'CAPTURED' : 'PARTIALLY_REFUNDED';
      if (action === 'refund') http.refunds = [refund(), newRefund()];
      await completeMutation(client, http.matching(actionPath(action), 'POST')[0],
        response(action === 'capture' ? payment('CAPTURED') : newRefund()));
      await screen.findByText('Action Completed:');
      expect(screen.queryByText(action === 'capture' ? 'Capture Payment Funds' : 'Issue Payment Refund')).toBeNull();
      expectRelatedInvalidation(client, families);
      await waitFor(() => expect(http.matching(paymentPath).length).toBeGreaterThan(1));
      await waitFor(() => expect(http.matching(`${paymentPath}/refunds`).length).toBeGreaterThan(1));
      if (action === 'refund') {
        await screen.findByText('new-refund-current');
        openAction(action);
        expect((screen.getByRole('spinbutton') as HTMLInputElement).value).toBe('65.00');
        expect((screen.getByLabelText('Refund Reason (Optional)') as HTMLInputElement).value).toBe('');
        expect(keyInput(action).value).not.toBe(`current-${action}-key`);
      }
      switchMerchant('B');
      expect(screen.queryByText('Action Completed:')).toBeNull();
    });

    it('resets a visible API error and edited form on merchant switching', async () => {
      const http = new HttpFixture();
      http.status = action === 'capture' ? 'AUTHORIZED' : 'CAPTURED';
      http.hold = (request) => request.method === 'POST';
      const client = mount();
      await screen.findByText('refund-only-A');
      openAction(action);
      enterAction(action, `failed-${action}-key`);
      submitAction(action);
      await waitFor(() => expect(http.matching(actionPath(action), 'POST')).toHaveLength(1));
      await completeMutation(client, http.matching(actionPath(action), 'POST')[0], response('current API error', 409));
      await screen.findByText('current API error');
      switchMerchant('B');
      expect(screen.queryByText('current API error')).toBeNull();
      await screen.findByText('Payment Not Found');
      switchMerchant('A');
      await screen.findByText('refund-only-A');
      expect(screen.queryByText(action === 'capture' ? 'Capture Payment Funds' : 'Issue Payment Refund')).toBeNull();
      openAction(action);
      expect(screen.queryByText('current API error')).toBeNull();
      if (action === 'refund') expectRefundForm(`failed-${action}-key`, '25.00', 'customer requested A refund');
      else expect(keyInput(action).value).not.toBe(`failed-${action}-key`);
    });
  });
});

describe('currency-safe payment details', () => {
  it.each(['AUTHORIZED', 'CAPTURED'] as const)('preserves historical USD display and blocks new %s financial actions', async (status) => {
    const http = new HttpFixture();
    http.status = status;
    http.currency = 'USD';
    http.refunds = [{ ...refund(), currency: 'USD' }];
    mount();
    await screen.findByText('Historical USD record. New captures and refunds support MYR only.');
    expect(screen.queryByRole('button', { name: 'Capture Funds' })).toBeNull();
    expect(screen.queryByRole('button', { name: 'Issue Refund' })).toBeNull();
    expect(screen.getAllByText(/US\$/).length).toBeGreaterThan(0);
  });

  it('does not combine mixed refund units or offer an incompatible refund', async () => {
    const http = new HttpFixture();
    http.refunds = [refund(), { ...refund(), id: 'usd-refund', currency: 'USD', amountCents: 5000 }];
    mount();
    await screen.findByText('Refund currency mismatch. Financial totals and new refunds are unavailable.');
    expect(screen.queryByRole('button', { name: 'Issue Refund' })).toBeNull();
    expect(screen.getAllByText('Unavailable: currency mismatch').length).toBeGreaterThan(0);
    expect(screen.getAllByText(/US\$/).length).toBeGreaterThan(0);
  });

  it('rejects fractional sen in refund input without submitting a request', async () => {
    const http = new HttpFixture();
    mount();
    await screen.findByText('refund-only-A');
    openAction('refund');
    fireEvent.change(screen.getByRole('spinbutton'), { target: { value: '1.005' } });
    fireEvent.submit(screen.getByRole('button', { name: 'Process Refund' }).closest('form')!);
    expect(await screen.findByText(/Please enter a positive MYR refund amount/)).toBeTruthy();
    expect(http.matching(actionPath('refund'), 'POST')).toHaveLength(0);
  });
});

describe('simulated gateway query and integration payments', () => {
  it('queries the payment, its refunds and only its own webhook deliveries', async () => {
    const http = new HttpFixture();
    http.deliveries = [{ id: 'delivery-A', type: 'payment.captured', state: 'DELIVERED', attempts: 1, paymentId,
      occurredAt: '2026-10-13T12:00:00Z' }];
    mount();
    await screen.findByText('payment.captured');
    const deliveriesPath = `/v1/webhooks/deliveries?page=0&size=20&paymentId=${paymentId}`;
    expect(http.matching(deliveriesPath)).toHaveLength(1);
    fireEvent.click(screen.getByRole('button', { name: 'Query (simulated gateway)' }));
    await screen.findByText(/Queried at .*: payment, refunds and webhook deliveries re-read\./);
    expect(screen.getByText(/Queried at/).getAttribute('role')).toBe('status');
    expect(http.matching(paymentPath)).toHaveLength(2);
    expect(http.matching(`${paymentPath}/refunds`)).toHaveLength(2);
    expect(http.matching(deliveriesPath)).toHaveLength(2);
  });

  it.each(['AUTHORIZED', 'CAPTURED'] as const)('keeps an integration-created %s payment read only', async (status) => {
    const http = new HttpFixture();
    http.status = status;
    http.idempotencyKey = 'int1:binding-A:table-7';
    mount();
    await screen.findByText(/Created by an API integration — read only\./);
    expect(screen.queryByRole('button', { name: 'Capture Funds' })).toBeNull();
    expect(screen.queryByRole('button', { name: 'Issue Refund' })).toBeNull();
    expect(screen.getByRole('button', { name: 'Query (simulated gateway)' })).toBeTruthy();
  });
});

describe('answers that fail or get lost', () => {
  const query = () => fireEvent.click(screen.getByRole('button', { name: 'Query (simulated gateway)' }));

  it('names no refunded or remaining amount and offers no refund while the refunds are unknown', async () => {
    const http = new HttpFixture();
    http.status = 'PARTIALLY_REFUNDED';
    http.fail = (request) => request.path.endsWith('/refunds') ? 503 : undefined;
    mount();
    expect((await screen.findByRole('alert')).textContent).toMatch(/Refunds could not be loaded/);
    expect(screen.queryByText(/RM\s?0\.00/)).toBeNull();
    expect(screen.queryByText('No refunds recorded for this payment')).toBeNull();
    expect(screen.queryByRole('button', { name: 'Issue Refund' })).toBeNull();
    http.fail = () => undefined;
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    await screen.findByText('refund-only-A');
    expect(screen.getAllByRole('button', { name: 'Issue Refund' }).length).toBeGreaterThan(0);
  });

  it('keeps the last known payment, refunds and deliveries when reading them again fails, as its message says', async () => {
    const http = new HttpFixture();
    http.deliveries = [{ id: 'delivery-A', type: 'payment.captured', state: 'DELIVERED', attempts: 1, paymentId, occurredAt: '2026-10-13T12:00:00Z' }];
    mount();
    await screen.findByText('payment.captured'); await screen.findByText('refund-only-A');
    http.fail = () => 503;
    query();
    await screen.findByText(/could not re-read payment, refunds, webhook deliveries\. Showing the last known values\./);
    expect(screen.queryByText('Payment Not Found')).toBeNull();
    expect(screen.getByText(/private-metadata-A/)).toBeTruthy();
    expect(screen.getByText('refund-only-A')).toBeTruthy();
    expect(screen.getByText('payment.captured')).toBeTruthy();
  });

  it.each([403, 404])('hides the payment once the server refuses it with %s', async (status) => {
    const http = new HttpFixture();
    mount(); await screen.findByText(/private-metadata-A/);
    http.fail = () => status;
    query();
    await screen.findByText('Payment Not Found');
    expect(screen.queryByText(/private-metadata-A/)).toBeNull();
    expect(screen.queryByRole('button', { name: 'Retry' })).toBeNull();
  });

  it('says that a payment could not be loaded, not that it does not exist, and can try again', async () => {
    const http = new HttpFixture();
    http.fail = (request) => request.path === paymentPath ? 503 : undefined;
    mount();
    await screen.findByText('This payment could not be loaded');
    expect(screen.queryByText('Payment Not Found')).toBeNull();
    http.fail = () => undefined;
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    await screen.findByText(/private-metadata-A/);
  });

  it('sends a refund without an answer again with the same key, also from a dialog that was closed in between', async () => {
    const http = new HttpFixture();
    http.fail = (request) => request.method === 'POST' ? 503 : undefined;
    mount(); await screen.findByText('refund-only-A');
    openAction('refund'); enterAction('refund', 'first-key', 'two books'); submitAction('refund');
    await screen.findByText('KaiPay is busy');
    fireEvent.click(screen.getByRole('button', { name: 'Close refund dialog' }));
    openAction('refund');
    expect(screen.getByText(/It is not known yet whether this refund was made/)).toBeTruthy();
    expect(keyInput('refund').value).toBe('first-key');
    expect((screen.getByRole('spinbutton') as HTMLInputElement).value).toBe('25.00');
    expect((screen.getByLabelText('Refund Reason (Optional)') as HTMLInputElement).value).toBe('two books');
    submitAction('refund');
    await waitFor(() => expect(http.matching(actionPath('refund'), 'POST')).toHaveLength(2));
    const [first, second] = http.matching(actionPath('refund'), 'POST');
    expect(second.headers.get('Idempotency-Key')).toBe(first.headers.get('Idempotency-Key'));
    expect(second.body).toEqual(first.body);
  });

  it('finds a refund whose answer was lost in the list, and does not offer to send it again', async () => {
    const http = new HttpFixture();
    http.fail = (request) => {
      if (request.method !== 'POST') return undefined;
      http.refunds = [refund(), { ...newRefund(), idempotencyKey: 'lost-key', reason: 'customer requested A refund' }];
      http.status = 'PARTIALLY_REFUNDED';
      return 503;
    };
    mount(); await screen.findByText('refund-only-A');
    openAction('refund'); enterAction('refund', 'lost-key'); submitAction('refund');
    expect((await screen.findByText(/Refund new-refund-current of RM\s?25\.00 successfully processed/))).toBeTruthy();
    expect(screen.queryByRole('dialog')).toBeNull();
    openAction('refund');
    expect(keyInput('refund').value).not.toBe('lost-key');
    expect((screen.getByRole('spinbutton') as HTMLInputElement).value).toBe('65.00');
    expect(http.matching(actionPath('refund'), 'POST')).toHaveLength(1);
  });

  const refuse = (status: number, code: string) => new Response(JSON.stringify({ status, code, message: `refused: ${code}` }), { status });

  /** Answers the refunds one after the other. The refund may be made although its answer is a failure. */
  const answer = (http: HttpFixture, ...answers: (() => Response)[]) => {
    http.hold = (request) => { if (request.method !== 'POST') return false; request.resolve(answers.shift()!()); return true; };
  };
  const lost = () => refuse(503, 'TEMPORARILY_UNAVAILABLE');
  const made = (http: HttpFixture, key: string, reason: string) => { http.refunds = [refund(), { ...newRefund(), idempotencyKey: key, reason }]; };
  const listFails = (http: HttpFixture) => { http.fail = (request) => request.path.endsWith('/refunds') ? 503 : undefined; };
  const changeAmount = (value: string) => fireEvent.change(screen.getByRole('spinbutton'), { target: { value } });

  it.each(['is read again', 'is still being read', 'cannot be read'])('sends only the same refund after leaving the page when its answer is missing and the list %s', async (list) => {
    const http = new HttpFixture();
    answer(http, lost, () => response(newRefund(), 201));
    mount(); await screen.findByText('refund-only-A');
    if (list === 'cannot be read') listFails(http);
    openAction('refund'); enterAction('refund', 'first-key', 'two books');
    const answers = http.hold;
    if (list === 'is still being read') http.hold = (request) => answers(request) || request.path.endsWith('/refunds');
    submitAction('refund');
    await screen.findByText('refused: TEMPORARILY_UNAVAILABLE');
    switchMerchant('B'); await screen.findByText('Payment Not Found');
    switchMerchant('A'); await screen.findByText('refund-only-A');
    expect(screen.getByText(/It is not known yet/)).toBeTruthy();
    openAction('refund');
    expectRefundForm('first-key', '25.00', 'two books');
    expect(keyInput('refund').readOnly).toBe(true);
    submitAction('refund');
    await screen.findByText(/successfully processed/);
    const [first, second] = http.matching(actionPath('refund'), 'POST');
    expect(second.headers.get('Idempotency-Key')).toBe(first.headers.get('Idempotency-Key'));
    expect(second.body).toEqual(first.body);
  });

  it('sends no refund from an open dialog once the refunds cannot be read again', async () => {
    const http = new HttpFixture();
    const client = mount(); await screen.findByText('refund-only-A');
    openAction('refund');
    listFails(http);
    await act(async () => { await client.invalidateQueries(); });
    submitAction('refund');
    expect(await screen.findAllByText(/may be out of date/)).toHaveLength(2);
    expect(http.matching(actionPath('refund'), 'POST')).toHaveLength(0);
  });

  it('keeps a refund that may have been made when its key is refused for another amount, until the list shows it', async () => {
    const http = new HttpFixture();
    answer(http, () => { made(http, 'first-key', 'two books'); return lost(); }, () => refuse(409, 'IDEMPOTENCY_CONFLICT'));
    mount(); await screen.findByText('refund-only-A');
    listFails(http);
    openAction('refund'); enterAction('refund', 'first-key', 'two books'); submitAction('refund');
    await screen.findByText('refused: TEMPORARILY_UNAVAILABLE');
    changeAmount('20.00'); submitAction('refund');
    await screen.findByText('refused: IDEMPOTENCY_CONFLICT');
    expect(screen.getByText(/It is not known yet/)).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Close refund dialog' }));
    openAction('refund');
    expectRefundForm('first-key', '25.00', 'two books');
    http.fail = () => undefined; query();
    await screen.findByText(/Refund new-refund-current of RM\s?25\.00 successfully processed/);
    expect(screen.queryByText(/It is not known yet/)).toBeNull();
  });

  it('finds a refund in the list after another amount with its key got no answer either', async () => {
    const http = new HttpFixture();
    answer(http, () => { made(http, 'first-key', 'two books'); return lost(); }, lost);
    mount(); await screen.findByText('refund-only-A');
    listFails(http);
    openAction('refund'); enterAction('refund', 'first-key', 'two books'); submitAction('refund');
    await screen.findByText('refused: TEMPORARILY_UNAVAILABLE');
    changeAmount('20.00'); submitAction('refund');
    await waitFor(() => expect(http.matching(actionPath('refund'), 'POST')).toHaveLength(2));
    await waitFor(() => expect((screen.getByRole('button', { name: 'Process Refund' }) as HTMLButtonElement).disabled).toBe(false));
    http.fail = () => undefined; query();
    await screen.findByText(/Refund new-refund-current of RM\s?25\.00 successfully processed/);
    expect(screen.queryByText(/It is not known yet/)).toBeNull();
  });

  it.each([[403, 'FORBIDDEN'], [429, 'RATE_LIMITED'], [422, 'DEMO_ACTIONS_USED_UP']])('still says that a refund is not known when sending it again gets %s, but not for a first try', async (status, code) => {
    const http = new HttpFixture();
    const refused = () => refuse(status, code);
    answer(http, refused, lost, refused);
    mount(); await screen.findByText('refund-only-A');
    openAction('refund'); enterAction('refund', 'first-key', 'two books');
    const sent = async (times: number) => {
      submitAction('refund');
      await waitFor(() => expect(http.matching(actionPath('refund'), 'POST')).toHaveLength(times));
      await waitFor(() => expect((screen.getByRole('button', { name: 'Process Refund' }) as HTMLButtonElement).disabled).toBe(false));
    };
    await sent(1); expect(screen.queryByText(/It is not known yet/)).toBeNull();
    await sent(2); expect(screen.getByText(/It is not known yet/)).toBeTruthy();
    await sent(3); expect(screen.getByText(/It is not known yet/)).toBeTruthy();
  });

  it('counts a refund that was made after somebody left the page, also while the list cannot be read', async () => {
    const http = new HttpFixture();
    http.hold = (request) => request.method === 'POST';
    mount(); await screen.findByText('refund-only-A');
    openAction('refund'); enterAction('refund', 'first-key', 'two books'); submitAction('refund');
    await waitFor(() => expect(http.matching(actionPath('refund'), 'POST')).toHaveLength(1));
    switchMerchant('B'); await screen.findByText('Payment Not Found');
    await act(async () => { http.matching(actionPath('refund'), 'POST')[0].resolve(response(newRefund(), 201)); });
    http.hold = (request) => request.path.endsWith('/refunds');
    switchMerchant('A'); await screen.findByText('refund-only-A');
    expect(screen.getByText('new-refund-current')).toBeTruthy();
    openAction('refund');
    expectRefundForm(null, '65.00', '');
  });

  it('still says that the refunds may be out of date after a refund, until they have been read again', async () => {
    const http = new HttpFixture();
    answer(http, lost, () => response(newRefund(), 201));
    const answers = http.hold;
    mount(); await screen.findByText('refund-only-A');
    listFails(http);
    openAction('refund'); enterAction('refund', 'first-key', 'two books'); submitAction('refund');
    await screen.findByText('refused: TEMPORARILY_UNAVAILABLE'); await screen.findByText(/may be out of date/);
    http.hold = (request) => answers(request) || request.path.endsWith('/refunds');
    submitAction('refund');
    await screen.findByText(/successfully processed/);
    expect(screen.getByText(/may be out of date/)).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Issue Refund' })).toBeNull();
  });

  it('recognises a refund in the list although its key was typed with a space', async () => {
    const http = new HttpFixture();
    answer(http, () => { made(http, 'first-key', 'two books'); return lost(); });
    mount(); await screen.findByText('refund-only-A');
    openAction('refund'); enterAction('refund', ' first-key ', 'two books'); submitAction('refund');
    await screen.findByText(/Refund new-refund-current of RM\s?25\.00 successfully processed/);
    expect(http.matching(actionPath('refund'), 'POST')[0].headers.get('Idempotency-Key')).toBe('first-key');
  });

  it.each(['退款-1', '  ', ''])('sends no refund with the key "%s", which no request can carry, and lets it be changed', async (key) => {
    const http = new HttpFixture();
    answer(http, () => response(newRefund(), 201));
    mount(); await screen.findByText('refund-only-A');
    openAction('refund'); enterAction('refund', key, 'two books'); submitAction('refund');
    await act(async () => { await new Promise((done) => setTimeout(done, 20)); });
    expect(http.matching(actionPath('refund'), 'POST')).toHaveLength(0);
    expect(screen.queryByText(/It is not known yet/)).toBeNull();
    expect(keyInput('refund').readOnly).toBe(false);
    enterAction('refund', 'first-key', 'two books'); submitAction('refund');
    await screen.findByText(/successfully processed/);
  });

  it('shows that a refund was refused because its key belongs to another refund, and no success', async () => {
    const http = new HttpFixture();
    http.hold = (request) => { if (request.method !== 'POST') return false; request.resolve(refuse(409, 'IDEMPOTENCY_CONFLICT')); return true; };
    mount(); await screen.findByText('refund-only-A');
    openAction('refund'); enterAction('refund', 'refund-key-A'); submitAction('refund');
    expect((await screen.findByRole('alert')).textContent).toBe('refused: IDEMPOTENCY_CONFLICT');
    await waitFor(() => expect(http.matching(actionPath('refund'))).toHaveLength(2));
    await act(async () => { await new Promise((done) => setTimeout(done, 20)); });
    expect(screen.queryByText(/successfully processed/)).toBeNull();
    expect(screen.getByText('refused: IDEMPOTENCY_CONFLICT')).toBeTruthy();
    expect(screen.queryByText(/It is not known yet/)).toBeNull();
  });

  it('does not take another refund with the same key for the one whose answer was lost', async () => {
    const http = new HttpFixture();
    http.fail = (request) => request.method === 'POST' ? 503 : undefined;
    mount(); await screen.findByText('refund-only-A');
    openAction('refund'); enterAction('refund', 'refund-key-A'); submitAction('refund');
    await screen.findByText('KaiPay is busy');
    await waitFor(() => expect(http.matching(actionPath('refund'))).toHaveLength(2));
    await act(async () => { await new Promise((done) => setTimeout(done, 20)); });
    expect(screen.queryByText(/successfully processed/)).toBeNull();
    expect(screen.getByText(/It is not known yet/)).toBeTruthy();
  });

  it('stops saying that a refund is not known once the server refuses it', async () => {
    const http = new HttpFixture();
    const answers = [refuse(503, 'TEMPORARILY_UNAVAILABLE'), refuse(400, 'REFUND_EXCEEDS_BALANCE')];
    http.hold = (request) => { if (request.method !== 'POST') return false; request.resolve(answers.shift()!); return true; };
    mount(); await screen.findByText('refund-only-A');
    openAction('refund'); enterAction('refund', 'first-key'); submitAction('refund');
    await screen.findByText(/It is not known yet/);
    submitAction('refund');
    await screen.findByText('refused: REFUND_EXCEEDS_BALANCE');
    expect(screen.queryByText(/It is not known yet/)).toBeNull();
  });

  it('says on the page that a refund is not known, without the success of an earlier one', async () => {
    const http = new HttpFixture();
    http.hold = (request) => {
      if (request.method !== 'POST') return false;
      const first = http.refunds.length === 1;
      if (first) http.refunds = [refund(), newRefund()];
      request.resolve(first ? response(newRefund(), 201) : refuse(503, 'TEMPORARILY_UNAVAILABLE'));
      return true;
    };
    mount(); await screen.findByText('refund-only-A');
    openAction('refund'); enterAction('refund', 'first-key'); submitAction('refund');
    expect((await screen.findByText(/successfully processed/)).closest('[role=status]')).toBeTruthy();
    await screen.findByText('new-refund-current');
    openAction('refund'); enterAction('refund', 'second-key'); submitAction('refund');
    await screen.findByText('refused: TEMPORARILY_UNAVAILABLE');
    fireEvent.click(screen.getByRole('button', { name: 'Close refund dialog' }));
    expect(screen.queryByText(/successfully processed/)).toBeNull();
    expect(screen.getByText(/It is not known yet/)).toBeTruthy();
  });

  it('offers no refund while the refunds cannot be read again, because one can be missing', async () => {
    const http = new HttpFixture();
    mount(); await screen.findByText('refund-only-A');
    listFails(http); query();
    expect((await screen.findByText(/may be out of date/)).textContent).toMatch(/Query/);
    expect(screen.queryByRole('button', { name: 'Issue Refund' })).toBeNull();
    switchMerchant('B'); await screen.findByText('Payment Not Found');
    switchMerchant('A'); await screen.findByText('refund-only-A');
    expect(screen.queryByRole('button', { name: 'Issue Refund' })).toBeNull();
    http.fail = () => undefined; query();
    await waitFor(() => expect(screen.getAllByRole('button', { name: 'Issue Refund' }).length).toBeGreaterThan(0));
  });

  it('offers no second refund while the first one is still being sent, also after leaving the page', async () => {
    const http = new HttpFixture();
    http.hold = (request) => request.method === 'POST';
    mount(); await screen.findByText('refund-only-A');
    openAction('refund'); enterAction('refund', 'first-key'); submitAction('refund');
    await waitFor(() => expect(http.matching(actionPath('refund'), 'POST')).toHaveLength(1));
    switchMerchant('B'); await screen.findByText('Payment Not Found');
    switchMerchant('A'); await screen.findByText('refund-only-A');
    expect(screen.queryByRole('button', { name: 'Issue Refund' })).toBeNull();
    http.refunds = [refund(), newRefund()];
    await act(async () => { http.matching(actionPath('refund'), 'POST')[0].resolve(response(newRefund(), 201)); });
    await screen.findByText('new-refund-current');
    expect(screen.getAllByRole('button', { name: 'Issue Refund' }).length).toBeGreaterThan(0);
  });

  it('says that the webhook deliveries on screen could not be read again', async () => {
    const http = new HttpFixture();
    http.deliveries = [{ id: 'delivery-A', type: 'payment.captured', state: 'DELIVERED', attempts: 1, paymentId, occurredAt: '2026-10-13T12:00:00Z' }];
    const client = mount(); await screen.findByText('payment.captured');
    http.fail = (request) => request.path.includes('/deliveries') ? 503 : undefined;
    await act(async () => { await client.invalidateQueries(); });
    expect((await screen.findByRole('alert')).textContent).toMatch(/deliveries could not be loaded/);
    expect(screen.getByText('payment.captured')).toBeTruthy();
  });

  it('shows the webhook delivery of a second partial refund, which does not change the payment', async () => {
    const http = new HttpFixture();
    http.status = 'PARTIALLY_REFUNDED';
    http.hold = (request) => {
      if (request.method !== 'POST') return false;
      http.refunds = [refund(), newRefund()];
      http.deliveries = [{ id: 'delivery-B', type: 'refund.completed', state: 'PENDING', attempts: 0, paymentId, occurredAt: '2026-10-13T12:00:00Z' }];
      request.resolve(response(newRefund(), 201)); return true;
    };
    mount(); await screen.findByText('No webhook deliveries recorded for this payment.');
    openAction('refund'); enterAction('refund', 'second-key'); submitAction('refund');
    await screen.findByText('refund.completed');
  });

  it('reads the payment again after a capture that failed, because it may have changed', async () => {
    const http = new HttpFixture();
    http.status = 'AUTHORIZED'; http.refunds = [];
    http.fail = (request) => {
      if (request.method !== 'POST') return undefined;
      http.status = 'CAPTURED';
      return 503;
    };
    mount(); await screen.findByText(/private-metadata-A/);
    openAction('capture'); submitAction('capture');
    await screen.findByText('KaiPay is busy');
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Capture Funds' })).toBeNull());
    expect(screen.getAllByRole('button', { name: 'Issue Refund' }).length).toBeGreaterThan(0);
  });

  it('shows the webhook deliveries that a capture adds', async () => {
    const http = new HttpFixture();
    http.status = 'AUTHORIZED'; http.refunds = [];
    http.hold = (request) => request.method === 'POST';
    const client = mount();
    client.setQueryData(['webhooks', merchantA, 'deliveries', 0, ''], { content: [] });
    await screen.findByText('No webhook deliveries recorded for this payment.');
    openAction('capture'); submitAction('capture');
    await waitFor(() => expect(http.matching(actionPath('capture'), 'POST')).toHaveLength(1));
    http.status = 'CAPTURED'; http.version = 2;
    http.deliveries = [{ id: 'delivery-A', type: 'payment.captured', state: 'PENDING', attempts: 0, paymentId, occurredAt: '2026-10-13T12:00:00Z' }];
    await act(async () => { http.matching(actionPath('capture'), 'POST')[0].resolve(response(payment('CAPTURED'))); });
    await screen.findByText('payment.captured');
    expect(client.getQueryState(['webhooks', merchantA, 'deliveries', 0, ''])?.isInvalidated).toBe(true);
  });

  it('shows the webhook delivery of an authorization that arrives while the page is open', async () => {
    const http = new HttpFixture();
    http.status = 'PROCESSING'; http.refunds = [];
    mount();
    await screen.findByText('No webhook deliveries recorded for this payment.');
    http.status = 'AUTHORIZED'; http.version = 2;
    http.deliveries = [{ id: 'delivery-A', type: 'payment.authorized', state: 'PENDING', attempts: 0, paymentId, occurredAt: '2026-10-13T12:00:00Z' }];
    await screen.findByText('payment.authorized', {}, { timeout: 3000 });
  });
});
