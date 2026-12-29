import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import { paymentsApi } from '../../api/paymentsApi';
import { DEV_MERCHANTS } from '../../config/devMerchants';
import { MerchantProvider } from '../../context/MerchantContext';
import { Payment } from '../../models/payment';
import { PaymentsListPage } from './PaymentsListPage';

const clients: QueryClient[] = [];
afterEach(() => { cleanup(); clients.splice(0).forEach((client) => client.clear()); vi.restoreAllMocks(); });

const payment = (number: number): Payment => ({
  id: `p-${number}`, merchantId: DEV_MERCHANTS[0].id, customerId: 'customer', amountCents: 100, currency: 'MYR', status: 'AUTHORIZED',
  idempotencyKey: `key-${number}`, metadata: {}, version: 1, createdAt: '2026-10-13T12:00:00Z', updatedAt: '2026-10-13T12:00:00Z',
});
/** Answers as the server does, for as many payments as there are at that moment. */
function mount(server: { payments: number; failure?: Error }) {
  vi.spyOn(paymentsApi, 'listPayments').mockImplementation(async ({ page = 0, size = 10 } = {}) => {
    if (server.failure) throw server.failure;
    const content = Array.from({ length: server.payments }, (_, index) => payment(index + 1)).slice(page * size, (page + 1) * size);
    const totalPages = Math.ceil(server.payments / size);
    return { content, totalElements: server.payments, totalPages, size, number: page, first: !page, last: page >= totalPages - 1, empty: !content.length };
  });
  const client = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: 30000 } } });
  clients.push(client);
  render(<QueryClientProvider client={client}><MerchantProvider memberships={DEV_MERCHANTS}>
    <MemoryRouter><PaymentsListPage /></MemoryRouter>
  </MerchantProvider></QueryClientProvider>);
}

describe('payments list', () => {
  it('leads back when the last page has become empty, instead of saying that no payment matches', async () => {
    const server = { payments: 11 };
    mount(server);
    await screen.findByText('p-1');
    fireEvent.click(screen.getByRole('button', { name: 'Next page' }));
    await screen.findByText('p-11');
    // Another user captured one, so that it no longer has the chosen status.
    server.payments = 10;
    fireEvent.click(screen.getByRole('button', { name: 'Refresh' }));
    await screen.findByText('p-1');
    expect(screen.queryByText('No matching payments found')).toBeNull();
    // The first page came from the cache, which still knew a second one.
    await screen.findByText((_, element) => element?.textContent === 'Found 10 payments');
    expect(screen.queryByRole('button', { name: 'Next page' })).toBeNull();
  });

  it('does not count payments that it could not read', async () => {
    mount({ payments: 3, failure: new Error('KaiPay is busy') });
    await screen.findByText('Failed to load payments: KaiPay is busy');
    expect(screen.queryByText(/^Found/)?.textContent ?? '').not.toMatch(/0/);
  });
});
