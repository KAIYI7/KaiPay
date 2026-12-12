import { afterEach, describe, expect, it } from 'vitest';
import { cleanup, render, screen } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { MerchantBalance } from '../../models/ledger';
import { MerchantBalanceFigure } from './MerchantBalanceFigure';

afterEach(cleanup);
function mount(availableBalanceCents: number, inTransitCents: number) {
  const balance: MerchantBalance = { merchantId: 'm', availableBalanceCents, inTransitCents, pendingSettlementCents: 0,
    totalVolumeCents: 0, totalFeesCents: 0, totalRefundsCents: 0, currency: 'MYR' };
  return render(<MemoryRouter><MerchantBalanceFigure balance={balance} className="figure" /></MemoryRouter>).container;
}
describe('merchant balance figure', () => {
  it('shows the unpaid balance, the amount in transit and a link to payouts', () => {
    const container = mount(6767, 1200);
    expect(container.querySelector('.figure')!.textContent).toMatch(/^RM.67\.67$/);
    expect(container.textContent).toMatch(/not yet paid out.*In transit: RM.12\.00/);
    expect(screen.getByRole('link', { name: 'View payouts' }).getAttribute('href')).toBe('/payouts');
  });
  it('keeps the sign of a deficit and explains it in words', () => {
    const container = mount(-6797, 0);
    expect(container.querySelector('.figure')!.textContent).toMatch(/^-.*67\.97$/);
    expect(container.textContent).toMatch(/deficit carries forward into the next payout.*In transit: RM.0\.00/);
  });
});
