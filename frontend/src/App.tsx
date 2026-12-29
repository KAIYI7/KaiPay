import React, { useEffect, useRef, useState } from 'react';
import { BrowserRouter, Routes, Route, Navigate, Outlet, useLocation } from 'react-router-dom';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { AuthProvider, useAuth } from './context/AuthContext';
import { MerchantProvider, useMerchant } from './context/MerchantContext';
import { SentRefund, SentRefundsContext } from './context/SentRefundsContext';
import { LanguageProvider, useLanguage } from './i18n/language';
import { ApiError } from './models/api';
import { isDemo, isDemoPath } from './config/demo';
import { StaleSessionError } from './api/fetchClient';
import { AppLayout } from './components/layout/AppLayout';
import { DashboardPage } from './pages/Dashboard/DashboardPage';
import { PaymentsListPage } from './pages/PaymentsList/PaymentsListPage';
import { PaymentDetailsPage } from './pages/PaymentDetails/PaymentDetailsPage';
import { PaymentSandboxPage } from './pages/PaymentSandbox/PaymentSandboxPage';
import { CheckoutSimulatorPage } from './pages/CheckoutSimulator/CheckoutSimulatorPage';
import { OutboxStreamPage } from './pages/OutboxStream/OutboxStreamPage';
import { DltExplorerPage } from './pages/DltExplorer/DltExplorerPage';
import { UnfinishedPage } from './pages/Unfinished/UnfinishedPage';
import { LedgerPage } from './pages/Ledger/LedgerPage';
import { LoginPage } from './pages/Login/LoginPage';
import { IntegrationPage } from './pages/Integration/IntegrationPage';
import { CallbacksPage } from './pages/Callbacks/CallbacksPage';
import { ReturnUrlsPage } from './pages/ReturnUrls/ReturnUrlsPage';
import { WebhooksPage } from './pages/Webhooks/WebhooksPage';
import { ReconciliationPage } from './pages/Reconciliation/ReconciliationPage';
import { PayoutsPage } from './pages/Payouts/PayoutsPage';
import { ApplicationsPage } from './pages/Onboarding/ApplicationsPage';
import { clearDraft } from './pages/Onboarding/ApplicationForm';
import { ReviewPage, ReviewQueuePage } from './pages/Onboarding/ReviewPage';
import { InvitationsPage } from './pages/Invitations/InvitationsPage';
import { SetupPage } from './pages/Setup/SetupPage';
import { PayPage } from './pages/Pay/PayPage';
import { StartPage } from './pages/Demo/StartPage';

// A new QueryClient is allocated for every authenticated lifetime, even when
// another account shares the same merchant. Unmounted mutation callbacks cannot
// reach the new principal's cache.
export function PrincipalQueries({ children }: { children: React.ReactNode }) {
  const [client] = useState(() => new QueryClient({ defaultOptions: {
    // always: the browser's word that it is offline would leave a page waiting without a message, and could send a refund
    // much later, after its page was closed. A request that fails says so.
    queries: { networkMode: 'always', refetchOnReconnect: true, retry: (count, error) => count < 1 && !(error instanceof StaleSessionError) &&
      !(error instanceof ApiError && [401, 403].includes(error.status)), refetchOnWindowFocus: false, staleTime: 30000 },
    mutations: { networkMode: 'always', retry: false },
  } }));
  useEffect(() => () => { void client.cancelQueries(); client.clear(); }, [client]);
  // Coming back to the window reads fresh data without rebuilding the page.
  const { checks } = useAuth();
  const seen = useRef(checks);
  useEffect(() => {
    if (seen.current === checks) return;
    seen.current = checks;
    void client.invalidateQueries();
  }, [checks, client]);
  return <QueryClientProvider client={client}>{children}</QueryClientProvider>;
}
function RoleRoutes({ role }: { role: string }) {
  const { user } = useAuth();
  const { t } = useLanguage();
  return user?.roles.includes(role) ? <Outlet /> : <p role="alert">{t.session.notPermitted}</p>;
}
function MerchantView({ children }: { children: React.ReactNode }) {
  const { activeMerchant } = useMerchant();
  // Without an active merchant there is nothing to show here, and applying for one is the next step.
  if (!activeMerchant.id) return <Navigate to="/applications" replace />;
  return <React.Fragment key={activeMerchant.id}>{children}</React.Fragment>;
}
/** What a user goes on with after a tab that came back has rebuilt every page. */
interface Kept { user: string; merchant?: string; refunds: SentRefund[] }
function SessionApp() {
  const { user, initializing, revision, signOuts } = useAuth();
  const { t } = useLanguage();
  const { pathname } = useLocation();
  const [kept, setKept] = useState<Kept | null>(null);
  const userId = user?.id;
  useEffect(() => { setKept(null); }, [signOuts]);
  useEffect(() => { if (userId) setKept((now) => now?.user === userId ? now : { user: userId, refunds: [] }); }, [userId]);
  useEffect(() => { if (!userId && !initializing) clearDraft(); }, [userId, initializing]);
  if (initializing) return <p className="p-8 text-slate-300">{t.session.initializing}</p>;
  if (isDemo() && !user?.merchants.length) return <StartPage />;
  // Every address shows the sign-in page while signed out, except the page for using a setup code. A new revision,
  // from signing in or out in another tab, empties that form.
  if (!user) return <Routes>
    <Route path="/setup" element={<SetupPage key={revision} />} />
    <Route path="*" element={<LoginPage />} />
  </Routes>;
  const isMerchant = user.roles.includes('MERCHANT');
  const home = isDemo() ? '/checkout-simulator' : !isMerchant ? '/events/outbox' : user.merchants.length ? '/dashboard' : '/applications';
  // The other pages would only show the refusals of the demo server.
  if (isDemo() && !isDemoPath(pathname)) return <Navigate to={home} replace />;
  const mine = kept?.user === user.id ? kept : { user: user.id, refunds: [] };
  // An answer that comes after another user has signed in changes nothing of theirs.
  const change = (update: (now: Kept) => Kept) => setKept((now) => now?.user === user.id ? update(now) : now);
  return <SentRefundsContext.Provider value={{ refunds: mine.refunds, change: (update) => change((now) => ({ ...now, refunds: update(now.refunds) })) }}>
  <PrincipalQueries key={revision}>
    <MerchantProvider memberships={user.merchants} initial={mine.merchant} onChange={(merchant) => change((now) => ({ ...now, merchant }))}>
      <Routes>
        <Route element={<AppLayout />}>
          <Route path="/" element={<Navigate to={home} replace />} />
          <Route element={<RoleRoutes role="MERCHANT" />}>
            <Route path="/dashboard" element={<MerchantView><DashboardPage /></MerchantView>} />
            <Route path="/payments" element={<MerchantView><PaymentsListPage /></MerchantView>} />
            <Route path="/payments/:id" element={<MerchantView><PaymentDetailsPage /></MerchantView>} />
            <Route path="/checkout-simulator" element={<MerchantView><CheckoutSimulatorPage /></MerchantView>} />
            <Route path="/sandbox" element={<MerchantView><PaymentSandboxPage /></MerchantView>} />
            <Route path="/integration" element={<MerchantView><IntegrationPage /></MerchantView>} />
            <Route path="/webhooks" element={<MerchantView><WebhooksPage /></MerchantView>} />
            <Route path="/payouts" element={<MerchantView><PayoutsPage /></MerchantView>} />
            <Route path="/reconciliation" element={<MerchantView><ReconciliationPage /></MerchantView>} />
            <Route path="/applications" element={<ApplicationsPage />} />
          </Route>
          <Route element={<RoleRoutes role="ADMIN" />}>
            <Route path="/events/outbox" element={<OutboxStreamPage />} />
            <Route path="/events/dlt" element={<DltExplorerPage />} />
            <Route path="/events/unfinished" element={<UnfinishedPage />} />
            <Route path="/admin/payouts" element={<PayoutsPage admin />} />
            <Route path="/admin/reconciliation" element={<ReconciliationPage admin />} />
            <Route path="/admin/applications" element={<ReviewQueuePage />} />
            <Route path="/admin/applications/:id" element={<ReviewPage />} />
            <Route path="/admin/invitations" element={<InvitationsPage />} />
            <Route path="/admin/callbacks" element={<CallbacksPage />} />
            <Route path="/admin/return-urls" element={<ReturnUrlsPage />} />
          </Route>
          <Route path="/ledger" element={isMerchant ? <MerchantView><LedgerPage /></MerchantView> : <LedgerPage />} />
          <Route path="*" element={<Navigate to={home} replace />} />
        </Route>
      </Routes>
    </MerchantProvider>
  </PrincipalQueries>
  </SentRefundsContext.Provider>;
}
/** Only the merchant pages are translated, so an administrator sees one language throughout. */
function Languages({ children }: { children: React.ReactNode }) {
  const { user } = useAuth();
  return <LanguageProvider onlyEnglish={!!user && !user.roles.includes('MERCHANT')}>{children}</LanguageProvider>;
}
const Portal = () => <AuthProvider><Languages><BrowserRouter><SessionApp /></BrowserRouter></Languages></AuthProvider>;
/** Decided before any sign-in code runs: a payer has no session, and a merchant's in the same browser is left alone. */
export const App: React.FC = () => !isDemo() && /^\/pay\/?$/.test(window.location.pathname)
  ? <LanguageProvider payer><PayPage /></LanguageProvider> : <Portal />;
