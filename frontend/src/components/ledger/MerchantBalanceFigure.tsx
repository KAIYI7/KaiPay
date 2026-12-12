import { Link } from 'react-router-dom';
import { MerchantBalance } from '../../models/ledger';
import { formatCentsToCurrency } from '../../utils/formatters';

/** The unpaid merchant balance, with what has already left it for a simulated payout. */
export function MerchantBalanceFigure({ balance, className }: { balance?: MerchantBalance; className: string }) {
  const available = balance?.availableBalanceCents ?? 0;
  const currency = balance?.currency || 'MYR';
  return <div className="mt-2">
    <div className={`${className} ${available < 0 ? 'text-amber-400' : 'text-emerald-400'}`}>{formatCentsToCurrency(available, currency)}</div>
    <p className="text-xs text-slate-400 mt-1">
      {available < 0 ? 'Refunds exceed unpaid earnings. The deficit carries forward into the next payout.' : 'Simulated ledger balance, not yet paid out'}
    </p>
    <p className="text-xs text-slate-400 mt-1">
      In transit: <span className="font-semibold text-slate-200 tabular-nums">{formatCentsToCurrency(balance?.inTransitCents ?? 0, currency)}</span>
      {' · '}<Link to="/payouts" className="text-emerald-400 underline">View payouts</Link>
    </p>
  </div>;
}
