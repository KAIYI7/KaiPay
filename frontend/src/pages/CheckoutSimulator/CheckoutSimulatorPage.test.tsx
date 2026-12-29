import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import { MerchantMembership } from '../../context/AuthContext';
import { MerchantProvider } from '../../context/MerchantContext';
import { resetSessionTransport, setCsrfToken } from '../../api/fetchClient';
import { DEV_MERCHANTS } from '../../config/devMerchants';
import { Payment, PaymentStatus } from '../../models/payment';
import { formatCentsToCurrency } from '../../utils/formatters';
import { CheckoutSimulatorPage } from './CheckoutSimulatorPage';
import { isIntegrationPayment } from '../../utils/integration';
import { scenarioAmount } from './scenarios';

const merchantA = DEV_MERCHANTS[0].id;
const paymentId = 'cccccccc-cccc-cccc-cccc-cccccccccccc';

function payment(status: PaymentStatus, amountCents = 5000, extra: Partial<Payment> = {}): Payment {
  return {
    id: paymentId, merchantId: merchantA, customerId: DEV_MERCHANTS[0].defaultCustomers[0].id, amountCents,
    currency: 'MYR', status, idempotencyKey: 'from-request', metadata: {}, version: 1,
    createdAt: '2026-12-05T00:00:00Z', updatedAt: '2026-12-05T00:00:00Z', ...extra,
  };
}
function json(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(status < 400 ? { data } : { message: data }), { status, headers: { 'Content-Type': 'application/json' } });
}

interface Call { path: string; method: string; key: string | null; body: unknown }
type Handler = (call: Call) => Response | Promise<Response> | 'network-error';

function stubHttp(handler: Handler) {
  const calls: Call[] = [];
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const headers = new Headers(init?.headers);
    const call = { path: String(input), method: init?.method || 'GET', key: headers.get('Idempotency-Key'),
      body: init?.body ? JSON.parse(String(init.body)) : undefined };
    calls.push(call);
    const result = await handler(call);
    if (result === 'network-error') throw new TypeError('Failed to fetch');
    return result;
  }));
  return calls;
}
// A request the test did not expect fails the test, even though the page would treat it as a network error.
let unexpected: string[] = [];
function unexpectedCall(call: Call): Response {
  unexpected.push(`${call.method} ${call.path}`);
  return json('unexpected', 500);
}
const creates = (calls: Call[]) => calls.filter((call) => call.method === 'POST' && call.path === '/v1/payments');
const captures = (calls: Call[]) => calls.filter((call) => call.method === 'POST' && call.path.endsWith('/capture'));

/** The cap is long, so that a slow machine does not reach it. The test of the cap itself passes a short one. */
function mount(readCapMs = 2000, memberships: MerchantMembership[] = DEV_MERCHANTS) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  render(<QueryClientProvider client={client}>
    <MerchantProvider memberships={memberships}>
      <MemoryRouter>
        <CheckoutSimulatorPage pollMs={5} readCapMs={readCapMs} />
      </MemoryRouter>
    </MerchantProvider>
  </QueryClientProvider>);
  return client;
}
const rm = (sen: number) => formatCentsToCurrency(sen, 'MYR');
const payButton = () => screen.getByRole('button', { name: /^(Retry )?Pay .* · simulated$/ });
const statusRegion = () => screen.getByRole('status');
const reads = (calls: Call[]) => calls.filter((call) => call.method === 'GET' && call.path === `/v1/payments/${paymentId}`);
const pause = (ms: number) => act(() => new Promise((resolve) => setTimeout(resolve, ms)));

beforeEach(() => { unexpected = []; resetSessionTransport(); setCsrfToken({ token: 'fixture-csrf', headerName: 'X-CSRF-TOKEN' }); });
afterEach(() => { cleanup(); expect(unexpected).toEqual([]); });

describe('amount rule', () => {
  it('sends only approvable order amounts for Approve, and the reserved amount for every other outcome', () => {
    expect(scenarioAmount('approve', '50.00')).toBe(5000);
    expect(scenarioAmount('approve', '0.01')).toBe(1);
    expect(scenarioAmount('approve', '9998.99')).toBe(999899);
    for (const blocked of ['9999.00', '10000', '6666.00', '7777', '8888.00', '0', '1.005', 'abc', '']) {
      expect(scenarioAmount('approve', blocked)).toBeNull();
    }
    expect(scenarioAmount('decline', 'anything')).toBe(999900);
    expect(scenarioAmount('reject', '1.00')).toBe(666600);
    expect(scenarioAmount('recover', '1.00')).toBe(888800);
    expect(scenarioAmount('hang', '1.00')).toBe(777700);
  });

  it('recognises integration-created payments by their key prefix', () => {
    expect(isIntegrationPayment('int1:binding:ref')).toBe(true);
    expect(isIntegrationPayment('key-123')).toBe(false);
    expect(isIntegrationPayment(undefined)).toBe(false);
  });

  it('has the options before the payment, except in the public demo', () => {
    mount();
    expect(payButton().compareDocumentPosition(screen.getByRole('radio', { name: 'Authorize only' })) & Node.DOCUMENT_POSITION_PRECEDING).toBeTruthy();
  });
  it('disables Pay with a visible, linked reason for a reserved amount, and shows the reserved amount for other outcomes', () => {
    const calls = stubHttp(unexpectedCall);
    mount();
    expect(payButton().textContent).toBe(`Pay ${rm(5000)} · simulated`);
    fireEvent.change(screen.getByLabelText('Order amount (RM)'), { target: { value: '6666.00' } });
    expect((payButton() as HTMLButtonElement).disabled).toBe(true);
    expect(payButton().getAttribute('aria-describedby')).toBe('pay-reason');
    expect(document.getElementById('pay-reason')?.textContent).toMatch(/reserved for other outcomes/);
    fireEvent.click(screen.getByRole('radio', { name: /Decline — insufficient funds/ }));
    expect((payButton() as HTMLButtonElement).disabled).toBe(false);
    expect(payButton().textContent).toBe(`Pay ${rm(999900)} · simulated`);
    expect(calls).toHaveLength(0);
  });
});

describe('customer of the merchant', () => {
  const created = { id: '55555555-5555-5555-5555-555555555555', name: 'Corner Books' };

  it('pays for a newly created merchant with the customer that came with it, without typing an ID', async () => {
    const customer = { id: '66666666-6666-6666-6666-666666666666', name: 'Demo Customer' };
    const calls = stubHttp((call) => call.method === 'POST' && call.path === '/v1/payments' ? json(payment('DECLINED')) : unexpectedCall(call));
    mount(2000, [{ ...created, customer }]);
    expect((screen.getByLabelText('Synthetic customer') as HTMLSelectElement).selectedOptions[0].text).toBe('Demo Customer (synthetic)');
    fireEvent.click(payButton());
    await waitFor(() => expect(creates(calls)).toHaveLength(1));
    expect(creates(calls)[0].body).toMatchObject({ customerId: customer.id });
    await within(statusRegion()).findByText('Simulated payment declined (DECLINED)');
  });

  it('still asks for an ID when the merchant came without a customer', () => {
    stubHttp(unexpectedCall);
    mount(2000, [{ ...created, customer: null }]);
    expect((payButton() as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(screen.getByLabelText('Customer ID'), { target: { value: '77777777-7777-7777-7777-777777777777' } });
    expect((payButton() as HTMLButtonElement).disabled).toBe(false);
  });
});

describe('simulated payment flow', () => {
  it('runs a sale: one create, status reads, then one capture with its own key, in one status region', async () => {
    let reads = 0;
    const calls = stubHttp((call) => {
      if (call.method === 'POST' && call.path === '/v1/payments') return json(payment('PROCESSING'));
      if (call.method === 'GET' && call.path === `/v1/payments/${paymentId}`) return json(payment(++reads < 2 ? 'PROCESSING' : 'AUTHORIZED'));
      if (call.method === 'POST' && call.path === `/v1/payments/${paymentId}/capture`) return json(payment('CAPTURED'));
      return unexpectedCall(call);
    });
    mount();
    fireEvent.click(payButton());
    await waitFor(() => expect(within(statusRegion()).getByText('Simulated payment approved · authorized and captured')).toBeTruthy());
    expect(screen.getAllByRole('status')).toHaveLength(1);
    expect(creates(calls)).toHaveLength(1);
    expect(creates(calls)[0].body).toMatchObject({ amountCents: 5000, currency: 'MYR', customerId: DEV_MERCHANTS[0].defaultCustomers[0].id });
    expect(captures(calls)).toHaveLength(1);
    expect(captures(calls)[0].key).toBeTruthy();
    expect(captures(calls)[0].key).not.toBe(creates(calls)[0].key);
    expect(screen.getByRole('link', { name: 'Manage this payment (query, capture, refund)' }).getAttribute('href')).toBe(`/payments/${paymentId}`);
    expect(screen.getByText('Statuses this page saw')).toBeTruthy();
  });

  it('does not capture when Authorize only is chosen', async () => {
    const calls = stubHttp((call) => call.method === 'POST' && call.path === '/v1/payments' ? json(payment('AUTHORIZED')) : json(payment('AUTHORIZED')));
    mount();
    fireEvent.click(screen.getByRole('radio', { name: 'Authorize only' }));
    fireEvent.click(payButton());
    await within(statusRegion()).findByText('Simulated payment approved · authorized, not captured');
    expect(captures(calls)).toHaveLength(0);
  });

  it('ignores a second click while the request is in flight', async () => {
    let release!: (value: Response) => void;
    const calls = stubHttp((call) => call.path === '/v1/payments' ? new Promise<Response>((resolve) => { release = resolve; }) : json(payment('DECLINED')));
    mount();
    const button = payButton();
    // Both clicks land before React re-renders, so only the busy guard can stop the second one.
    act(() => { button.click(); button.click(); });
    await waitFor(() => expect(creates(calls)).toHaveLength(1));
    expect(screen.getByRole('button', { name: 'Processing (simulated)…' })).toHaveProperty('disabled', true);
    release(json(payment('DECLINED', 5000, { failureCode: 'INSUFFICIENT_FUNDS' })));
    await within(statusRegion()).findByText('Simulated payment declined (INSUFFICIENT_FUNDS)');
    expect(creates(calls)).toHaveLength(1);
  });

  it('retries a lost create with the same idempotency key and body, and locks the controls meanwhile', async () => {
    let attempt = 0;
    const calls = stubHttp((call) => {
      if (call.path === '/v1/payments') return ++attempt === 1 ? 'network-error' : json(payment('FAILED', 666600, { failureCode: 'GATEWAY_REJECTED' }));
      return unexpectedCall(call);
    });
    mount();
    fireEvent.click(screen.getByRole('radio', { name: /Gateway rejects/ }));
    fireEvent.click(payButton());
    await within(statusRegion()).findByText('Simulated payment not confirmed');
    expect(within(statusRegion()).getByText(/Retry sends the same idempotency key/)).toBeTruthy();
    expect(screen.getByRole('radio', { name: /Gateway rejects/ }).closest('fieldset[disabled]')).not.toBeNull();
    expect(payButton().textContent).toBe(`Retry Pay ${rm(666600)} · simulated`);
    fireEvent.click(payButton());
    await within(statusRegion()).findByText('Simulated payment failed (GATEWAY_REJECTED)');
    expect(creates(calls)).toHaveLength(2);
    expect(creates(calls)[1].key).toBe(creates(calls)[0].key);
    expect(creates(calls)[1].body).toEqual(creates(calls)[0].body);
  });

  it('stops reading after the cap and says the payment is still processing', async () => {
    const calls = stubHttp(() => json(payment('PROCESSING', 777700)));
    mount(60);
    fireEvent.click(screen.getByRole('radio', { name: /Never answers/ }));
    fireEvent.click(payButton());
    await within(statusRegion()).findByText('Still processing (simulated)');
    expect(creates(calls)[0].body).toMatchObject({ amountCents: 777700 });
    const count = reads(calls).length;
    await pause(40);
    expect(reads(calls)).toHaveLength(count);
  });

  it('stops on a refused status read instead of waiting for the cap', async () => {
    const calls = stubHttp((call) => call.method === 'POST' ? json(payment('PROCESSING')) : json('The payment does not exist', 404));
    mount();
    fireEvent.click(payButton());
    await within(statusRegion()).findByText('Simulated payment status unavailable');
    expect(reads(calls)).toHaveLength(1);
  });

  it.each([409, 503])('treats a %s create as unknown and retries it with the same key', async (status) => {
    let attempt = 0;
    const calls = stubHttp((call) => call.path === '/v1/payments' ? (++attempt === 1 ? json('Busy with this key', status) : json(payment('CAPTURED'))) : unexpectedCall(call));
    mount();
    fireEvent.click(payButton());
    await within(statusRegion()).findByText('Simulated payment not confirmed');
    fireEvent.click(payButton());
    await within(statusRegion()).findByText('Simulated payment approved · authorized and captured');
    expect(creates(calls)[1].key).toBe(creates(calls)[0].key);
  });

  it('treats a validation refusal as final: Pay stays disabled with a linked reason, and New checkout mints a new key', async () => {
    let attempt = 0;
    const calls = stubHttp((call) => call.path === '/v1/payments' ? (++attempt === 1 ? json('Customer does not belong to this merchant', 422) : json(payment('DECLINED'))) : unexpectedCall(call));
    mount();
    fireEvent.click(payButton());
    await within(statusRegion()).findByText('Simulated payment request refused');
    expect(payButton()).toHaveProperty('disabled', true);
    expect(payButton().getAttribute('aria-describedby')).toBe('checkout-status');
    fireEvent.click(screen.getByRole('button', { name: 'New checkout' }));
    fireEvent.click(payButton());
    await waitFor(() => expect(creates(calls)).toHaveLength(2));
    expect(creates(calls)[1].key).not.toBe(creates(calls)[0].key);
  });

  it('ignores late results after New checkout or unmount, so an abandoned payment is never captured', async () => {
    const held: ((value: Response) => void)[] = [];
    const calls = stubHttp((call) => {
      if (call.path === '/v1/payments') return json(payment('PROCESSING'));
      if (call.method === 'GET') return new Promise<Response>((resolve) => { held.push(resolve); });
      return unexpectedCall(call);
    });
    mount();
    fireEvent.click(payButton());
    await waitFor(() => expect(held.length).toBe(1));
    fireEvent.click(screen.getByRole('button', { name: 'New checkout' }));
    await act(async () => { held[0](json(payment('AUTHORIZED'))); });
    await pause(20);
    expect(within(statusRegion()).getByText('Ready')).toBeTruthy();
    expect(captures(calls)).toHaveLength(0);

    fireEvent.click(payButton());
    await waitFor(() => expect(held.length).toBe(2));
    cleanup();
    await act(async () => { held[1](json(payment('AUTHORIZED'))); });
    await pause(20);
    expect(captures(calls)).toHaveLength(0);
  });

  it.each(['while the payment is processing', 'while the capture is on its way', 'after no answer'] as const)(
    'has the lists read again when somebody leaves %s', async (moment) => {
      let answer: ((value: Response) => void) | undefined;
      const calls = stubHttp((call) => {
        if (call.path === '/v1/payments') return moment === 'after no answer' ? json('Busy', 503) :
          json(payment(moment === 'while the payment is processing' ? 'PROCESSING' : 'AUTHORIZED'));
        return new Promise<Response>((resolve) => { answer = resolve; });
      });
      const client = mount();
      const lists = [['payments', merchantA, 'recent'], ['payments', merchantA, 0, 10, ''], ['ledger-balance', merchantA], ['webhooks', merchantA, 'endpoint']];
      const old = () => lists.map((key) => client.getQueryState(key)?.isInvalidated);
      const fill = () => lists.forEach((key) => client.setQueryData(key, {}));
      fill();
      fireEvent.click(payButton());
      if (moment === 'after no answer') await within(statusRegion()).findByText('Simulated payment not confirmed');
      else await waitFor(() => expect(answer).toBeTruthy());
      if (moment === 'while the capture is on its way') {
        // The lists can have been read since the payment was created.
        fill();
        cleanup();
        await act(async () => { answer!(json(payment('CAPTURED'))); });
      } else cleanup();
      expect(old()).toEqual([true, true, true, true]);
      expect(creates(calls)).toHaveLength(1);
    });

  it('keeps a failed auto-capture visible and retries it with the same capture key', async () => {
    let captureAttempt = 0;
    const calls = stubHttp((call) => {
      if (call.path === '/v1/payments') return json(payment('AUTHORIZED'));
      if (call.path.endsWith('/capture')) return ++captureAttempt === 1 ? json('Temporarily unavailable', 503) : json(payment('CAPTURED'));
      return json(payment('AUTHORIZED'));
    });
    mount();
    fireEvent.click(payButton());
    await within(statusRegion()).findByText('Simulated payment authorized, not captured');
    fireEvent.click(screen.getByRole('button', { name: 'Retry capture · simulated' }));
    await within(statusRegion()).findByText('Simulated payment approved · authorized and captured');
    expect(captures(calls)).toHaveLength(2);
    expect(captures(calls)[1].key).toBe(captures(calls)[0].key);
  });

  it('labels every payment action as simulated and starts a new intent on New checkout', async () => {
    const calls = stubHttp(() => json(payment('DECLINED', 999900, { failureCode: 'INSUFFICIENT_FUNDS' })));
    mount();
    expect(screen.getByText('SIMULATED CHECKOUT · KaiPay test mode · no real money moves')).toBeTruthy();
    fireEvent.click(screen.getByRole('radio', { name: /Decline — insufficient funds/ }));
    fireEvent.click(payButton());
    await within(statusRegion()).findByText('Simulated payment declined (INSUFFICIENT_FUNDS)');
    fireEvent.click(screen.getByRole('button', { name: 'New checkout' }));
    expect(within(statusRegion()).getByText('Ready')).toBeTruthy();
    for (const button of screen.getAllByRole('button')) {
      if (/pay|capture|refund/i.test(button.textContent || '')) expect(button.textContent).toMatch(/simulated/);
    }
    fireEvent.click(payButton());
    await waitFor(() => expect(creates(calls)).toHaveLength(2));
    expect(creates(calls)[1].key).not.toBe(creates(calls)[0].key);
  });
});
