import React from 'react';
import { useAuth } from '../../context/AuthContext';
import { useMerchant } from '../../context/MerchantContext';
import { useLanguage } from '../../i18n/language';
import { NavLink } from 'react-router-dom';
import { isDemo, isDemoPath } from '../../config/demo';
import { LayoutDashboard, CreditCard, ShoppingCart, FlaskConical, Layers, AlertOctagon, BookOpen, Webhook, ListChecks, Banknote, ClipboardList, UserPlus, Plug, Undo2, Hourglass } from 'lucide-react';

export const Sidebar: React.FC<{ open: boolean; onNavigate: () => void }> = ({ open, onNavigate }) => {
  const { user } = useAuth();
  const { t } = useLanguage();
  const isAdmin = user?.roles.includes('ADMIN');
  const isMerchant = user?.roles.includes('MERCHANT');
  const { availableMerchants } = useMerchant();
  // A merchant user without an active merchant can only apply for one.
  const onlyApplications = isMerchant && !availableMerchants.length;
  const paymentCoreItems = [
    { label: t.layout.dashboard, path: '/dashboard', icon: LayoutDashboard },
    { label: t.layout.payments, path: '/payments', icon: CreditCard },
    { label: t.layout.checkout, path: '/checkout-simulator', icon: ShoppingCart },
    { label: t.layout.sandbox, path: '/sandbox', icon: FlaskConical },
    { label: t.layout.integration, path: '/integration', icon: Plug },
    { label: t.layout.webhooks, path: '/webhooks', icon: Webhook },
    { label: 'Outbox Stream', path: '/events/outbox', icon: Layers },
    { label: 'DLT Explorer', path: '/events/dlt', icon: AlertOctagon },
    { label: 'Unfinished payments', path: '/events/unfinished', icon: Hourglass },
  ].filter((item) => item.path.startsWith('/events') ? isAdmin : isMerchant && !onlyApplications);
  paymentCoreItems.push({ label: t.layout.applications, path: isAdmin ? '/admin/applications' : '/applications', icon: ClipboardList });
  if (isAdmin) paymentCoreItems.push({ label: 'Merchant users', path: '/admin/invitations', icon: UserPlus },
    { label: 'Merchant callbacks', path: '/admin/callbacks', icon: Webhook },
    { label: 'Return addresses', path: '/admin/return-urls', icon: Undo2 });

  const financialCoreItems = [
    { label: t.layout.ledger, path: '/ledger', icon: BookOpen },
    { label: t.layout.payouts, path: isAdmin ? '/admin/payouts' : '/payouts', icon: Banknote },
    { label: t.layout.reconciliation, path: isAdmin ? '/admin/reconciliation' : '/reconciliation', icon: ListChecks },
  ];

  const shown = (item: { path: string }) => !isDemo() || isDemoPath(item.path);

  return (
    // Its last line moves down when a page grows, and the browser would scroll along with it, away from what was opened.
    <aside id="workspace-navigation" className={`${open ? 'flex' : 'hidden'} lg:flex [overflow-anchor:none] w-full lg:w-60 bg-slate-900/95 border-b lg:border-b-0 lg:border-r border-slate-800 flex-col justify-between gap-6 p-4 shrink-0`}>
      <div className="space-y-6">
        {/* Payment Core Navigation */}
        <div>
          <div className="text-xs font-semibold text-slate-400 uppercase tracking-wider px-3 mb-2">
            {isMerchant ? t.layout.merchantWorkspace : 'Operator diagnostics'}
          </div>
          <nav aria-label={t.layout.paymentNavigation} className="space-y-1">
            {paymentCoreItems.filter(shown).map((item) => {
              const Icon = item.icon;
              return (
                <NavLink
                  key={item.path}
                  to={item.path}
                  onClick={onNavigate}
                  className={({ isActive }) =>
                    `flex items-center gap-3 px-3 py-2.5 rounded-lg text-sm font-medium transition-colors ${
                      isActive
                        ? 'bg-emerald-600/15 text-emerald-400 border border-emerald-500/20'
                        : 'text-slate-400 hover:text-slate-200 hover:bg-slate-800/60'
                    }`
                  }
                >
                  <Icon className="w-4 h-4" />
                  <span>{item.label}</span>
                </NavLink>
              );
            })}
          </nav>
        </div>

        {/* Accounting and report navigation */}
        {!onlyApplications && <div>
          <div className="text-xs font-semibold text-slate-400 uppercase tracking-wider px-3 mb-2">
            {t.layout.accounting}
          </div>
          <nav aria-label={t.layout.accountingNavigation} className="space-y-1">
            {financialCoreItems.filter(shown).map((item) => {
              const Icon = item.icon;
              return (
                <NavLink
                  key={item.path}
                  to={item.path}
                  onClick={onNavigate}
                  className={({ isActive }) =>
                    `flex items-center gap-3 px-3 py-2.5 rounded-lg text-sm font-medium transition-colors ${
                      isActive
                        ? 'bg-emerald-600/15 text-emerald-400 border border-emerald-500/20'
                        : 'text-slate-400 hover:text-slate-200 hover:bg-slate-800/60'
                    }`
                  }
                >
                  <Icon className="w-4 h-4" />
                  <span>{item.label}</span>
                </NavLink>
              );
            })}
          </nav>
        </div>}
      </div>

      <div className="p-3 bg-slate-800/40 border border-slate-800 rounded-xl">
        <div className="text-xs font-semibold text-slate-300">{t.layout.simulatedPayments}</div>
        <div className="text-xs text-slate-400 mt-0.5">{t.layout.noRealMoney}</div>
      </div>
    </aside>
  );
};
