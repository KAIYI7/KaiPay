import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, render, screen } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import { ledgerApi } from '../../api/ledgerApi';
import { paymentsApi } from '../../api/paymentsApi';
import { DEV_MERCHANTS } from '../../config/devMerchants';
import { MerchantProvider } from '../../context/MerchantContext';
import { PageResponse, Payment } from '../../models/payment';
import { DashboardPage } from './DashboardPage';

const clients: QueryClient[] = [];
afterEach(() => { cleanup(); clients.splice(0).forEach((client) => client.clear()); vi.restoreAllMocks(); });

const none: PageResponse<Payment> = { content: [], totalElements: 0, totalPages: 0, size: 5, number: 0, first: true, last: true, empty: true };
function mount(payments: Promise<PageResponse<Payment>>) {
  vi.spyOn(paymentsApi, 'listPayments').mockReturnValue(payments);
  vi.spyOn(ledgerApi, 'getMerchantBalance').mockResolvedValue({ merchantId: DEV_MERCHANTS[0].id, currency: 'MYR',
    availableBalanceCents: 0, inTransitCents: 0, pendingSettlementCents: 0, totalVolumeCents: 0, totalFeesCents: 0, totalRefundsCents: 0 });
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  clients.push(client);
  render(<QueryClientProvider client={client}><MerchantProvider memberships={DEV_MERCHANTS}>
    <MemoryRouter><DashboardPage /></MemoryRouter>
  </MerchantProvider></QueryClientProvider>);
}
const tile = () => screen.getByText('Recent Payments Recorded').parentElement!.textContent;

describe('numbers of payments', () => {
  it('are not zero while nobody knows them', async () => {
    let fail: (reason: Error) => void = () => undefined;
    mount(new Promise((_, reject) => { fail = reject; }));
    expect(tile()).not.toMatch(/0/);
    expect(screen.queryByText('No recent records')).toBeNull();
    await act(async () => { fail(new Error('KaiPay is busy')); });
    await screen.findByText('Failed to load payments: KaiPay is busy');
    expect(tile()).not.toMatch(/0/);
    expect(screen.queryByText('No recent records')).toBeNull();
  });

  it('are zero for a merchant without payments', async () => {
    mount(Promise.resolve(none));
    await screen.findByText('No recent records');
    expect(tile()).toMatch(/0Total in database: 0$/);
  });
});
