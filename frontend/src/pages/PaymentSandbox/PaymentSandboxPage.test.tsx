import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import { MerchantMembership } from '../../context/AuthContext';
import { MerchantProvider } from '../../context/MerchantContext';
import { DEV_MERCHANTS } from '../../config/devMerchants';
import { paymentsApi } from '../../api/paymentsApi';
import { ApiError } from '../../models/api';
import { PaymentSandboxPage } from './PaymentSandboxPage';

const clients: QueryClient[] = [];
afterEach(() => { cleanup(); clients.splice(0).forEach((client) => client.clear()); vi.restoreAllMocks(); });
function mount(memberships: MerchantMembership[] = DEV_MERCHANTS) {
  const create = vi.spyOn(paymentsApi, 'createPayment').mockImplementation(() => new Promise(() => {}));
  const client = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  clients.push(client);
  render(<QueryClientProvider client={client}><MerchantProvider memberships={memberships}>
    <MemoryRouter><PaymentSandboxPage /></MemoryRouter>
  </MerchantProvider></QueryClientProvider>);
  return { create, client };
}

describe('MYR payment sandbox', () => {
  it('sends MYR and exact sen with the originating merchant', async () => {
    const { create } = mount();
    expect((screen.getByLabelText('Currency') as HTMLInputElement).readOnly).toBe(true);
    fireEvent.change(screen.getByLabelText('Amount (MYR)'), { target: { value: '1.01' } });
    fireEvent.click(screen.getByRole('button', { name: /1\. Test Idempotent Replay/ }));
    await waitFor(() => expect(create).toHaveBeenCalledTimes(1));
    expect(create.mock.calls[0][1]).toMatchObject({ amountCents: 101, currency: 'MYR' });
    expect(create.mock.calls[0][2]).toBe(DEV_MERCHANTS[0].id);
  });

  it.each(['', '0', '-1', '1.005', '90071992547409.92'])(
    'rejects %s without silently substituting or rounding a payment', (input) => {
      const { create } = mount();
      fireEvent.change(screen.getByLabelText('Amount (MYR)'), { target: { value: input } });
      fireEvent.click(screen.getByRole('button', { name: /1\. Test Idempotent Replay/ }));
      expect(create).not.toHaveBeenCalled();
      expect(screen.getByText(/Enter a positive MYR amount/)).toBeTruthy();
    });

  it('uses the customer that came with a newly created merchant', async () => {
    const customer = { id: '66666666-6666-6666-6666-666666666666', name: 'Demo Customer' };
    const { create } = mount([{ id: '55555555-5555-5555-5555-555555555555', name: 'Corner Books', customer }]);
    expect((screen.getByLabelText('Customer (Tenant Scoped)') as HTMLSelectElement).selectedOptions[0].text).toBe('Demo Customer');
    fireEvent.click(screen.getByRole('button', { name: /1\. Test Idempotent Replay/ }));
    await waitFor(() => expect(create).toHaveBeenCalledTimes(1));
    expect(create.mock.calls[0][1]).toMatchObject({ customerId: customer.id });
  });

  it('has the payments read again when the answer was lost, because the payment can exist', async () => {
    const { create, client } = mount();
    const lists = ['payments', DEV_MERCHANTS[0].id, 'recent'];
    client.setQueryData(lists, {});
    create.mockRejectedValue(new ApiError({ status: 503, error: 'Unavailable', message: 'KaiPay is busy', path: '', timestamp: '' }));
    fireEvent.click(screen.getByRole('button', { name: 'Submit Payment (HTTP POST)' }));
    await screen.findByText(/KaiPay is busy/);
    expect(client.getQueryState(lists)?.isInvalidated).toBe(true);
  });

  it('retains the RM25 payload conflict scenario in integer sen', async () => {
    const { create } = mount();
    fireEvent.change(screen.getByLabelText('Amount (MYR)'), { target: { value: '1.01' } });
    fireEvent.click(screen.getByRole('button', { name: /2\. Test Payload Conflict/ }));
    await waitFor(() => expect(create).toHaveBeenCalledTimes(1));
    expect(create.mock.calls[0][1]).toMatchObject({ amountCents: 2601, currency: 'MYR' });
  });
});
