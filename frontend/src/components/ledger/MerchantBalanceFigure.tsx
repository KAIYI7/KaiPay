import { Link } from 'react-router-dom';
import { isDemo } from '../../config/demo';
import { useLanguage } from '../../i18n/language';
import { MerchantBalance } from '../../models/ledger';
import { formatCentsToCurrency } from '../../utils/formatters';

/** The unpaid merchant balance, with what has already left it for a simulated payout. */
export function MerchantBalanceFigure({ balance, className }: { balance?: MerchantBalance; className: string }) {
  const { t } = useLanguage();
  const available = balance?.availableBalanceCents ?? 0;
  const currency = balance?.currency || 'MYR';
  return <div className="mt-2">
    <div className={`${className} ${available < 0 ? 'text-amber-400' : 'text-emerald-400'}`}>{formatCentsToCurrency(available, currency)}</div>
    <p className="text-xs text-slate-400 mt-1">
      {available < 0 ? t.balance.deficit : t.balance.unpaid}
    </p>
    {/* The demo has no payouts, so nothing is ever in transit. */}
    {!isDemo() && <p className="text-xs text-slate-400 mt-1">
      {t.balance.inTransit(<span className="font-semibold text-slate-200 tabular-nums">{formatCentsToCurrency(balance?.inTransitCents ?? 0, currency)}</span>)}
      {' · '}<Link to="/payouts" className="text-emerald-400 underline">{t.balance.viewPayouts}</Link>
    </p>}
  </div>;
}
