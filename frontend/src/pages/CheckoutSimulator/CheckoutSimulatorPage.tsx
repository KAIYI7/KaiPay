import React, { useEffect, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { useQueryClient } from '@tanstack/react-query';
import { paymentsApi } from '../../api/paymentsApi';
import { isDemo } from '../../config/demo';
import { customersOf } from '../../config/devMerchants';
import { MerchantMembership } from '../../context/AuthContext';
import { useMerchant } from '../../context/MerchantContext';
import { ApiError, retryableStatus, statusOf } from '../../models/api';
import { CreatePaymentRequest, Payment, PaymentStatus } from '../../models/payment';
import { Card } from '../../components/common/Card';
import { Input } from '../../components/common/Input';
import { Select } from '../../components/common/Select';
import { PaymentStatusBadge } from '../../components/payment/PaymentStatusBadge';
import { useLanguage } from '../../i18n/language';
import { formatCentsToCurrency, generateIdempotencyKey } from '../../utils/formatters';
import { SCENARIOS, ScenarioId, scenarioAmount } from './scenarios';

type Mode = 'sale' | 'authorize';

/** One payment intent: the key and body are fixed when Pay is first pressed and reused for every retry. */
interface Intent {
  key: string;
  body: CreatePaymentRequest;
  mode: Mode;
}

interface Seen { status: PaymentStatus; at: Date }
interface Problem { failure: unknown; retryable: boolean }

const newOrderId = () => 'ORD-' + Math.floor(10000 + Math.random() * 90000);
const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));
const inFlight = (status: PaymentStatus) => status === 'CREATED' || status === 'PROCESSING';
const focusRing = 'focus-visible:outline focus-visible:outline-[3px] focus-visible:outline-offset-2';
// Outcome unknown or the server was busy with this key: retry with the same key and body. Any other 4xx means the
// server refused the request, so no payment exists under this key.
const READ_TIMEOUT_MS = 5000;

export const CheckoutSimulatorPage: React.FC<{ pollMs?: number; readCapMs?: number }> = (props) => {
  const { activeMerchant } = useMerchant();
  // A merchant switch starts a new page lifetime, so no intent or result crosses tenants.
  return <MerchantCheckoutSimulator key={activeMerchant.id} merchant={activeMerchant} {...props} />;
};

const MerchantCheckoutSimulator: React.FC<{ merchant: MerchantMembership; pollMs?: number; readCapMs?: number }> = ({
  merchant, pollMs = 1000, readCapMs = 30000,
}) => {
  const { id: merchantId, name: merchantName } = merchant;
  const { t, formatTime, errorText, failureText } = useLanguage();
  const queryClient = useQueryClient();
  const customers = customersOf(merchant);

  const [ringgit, setRinggit] = useState('50.00');
  const [scenario, setScenario] = useState<ScenarioId>('approve');
  const [mode, setMode] = useState<Mode>('sale');
  const [customerId, setCustomerId] = useState(customers[0]?.id || '');
  const [orderId, setOrderId] = useState(newOrderId);

  const [intent, setIntent] = useState<Intent | null>(null);
  const [payment, setPayment] = useState<Payment | null>(null);
  const [seen, setSeen] = useState<Seen[]>([]);
  const [paying, setPaying] = useState(false);
  const [stalled, setStalled] = useState(false);
  const [payError, setPayError] = useState<Problem | null>(null);
  const [captureKey, setCaptureKey] = useState<string | null>(null);
  const [capturing, setCapturing] = useState(false);
  const [captureError, setCaptureError] = useState<Problem | null>(null);
  const [readError, setReadError] = useState<Problem | null>(null);
  const [lastResponse, setLastResponse] = useState<unknown>(null);

  // Results from an abandoned checkout (New checkout, unmount) are ignored.
  const run = useRef(0);
  const busy = useRef(false);
  useEffect(() => () => { run.current++; }, []);

  const amountCents = intent ? intent.body.amountCents : scenarioAmount(scenario, ringgit);
  const amountText = amountCents === null ? '—' : formatCentsToCurrency(amountCents, 'MYR');
  const payReason = intent ? null : amountCents === null ? t.checkout.approveRule :
    !customerId.trim() ? t.checkout.customerRequired : null;

  const record = (next: Payment) => {
    setPayment(next);
    setLastResponse(next);
    setSeen((list) => list.length && list[list.length - 1].status === next.status ? list : [...list, { status: next.status, at: new Date() }]);
  };
  /** Also after somebody has left this page, and without an answer: the payment can have been made or captured. */
  const refreshLists = () => {
    for (const queryKey of [['payments', merchantId], ['payment', merchantId], ['ledger-balance', merchantId],
      ['ledger-journals', merchantId], ['webhooks', merchantId]]) {
      void queryClient.invalidateQueries({ queryKey });
    }
  };

  async function capture(target: Payment, key: string, token: number) {
    setCapturing(true);
    setCaptureError(null);
    try {
      const captured = await paymentsApi.capturePayment(target.id, key, merchantId).finally(refreshLists);
      if (token !== run.current) return;
      record(captured);
    } catch (error) {
      if (token !== run.current) return;
      setCaptureError({ failure: error, retryable: retryableStatus(statusOf(error)) });
    } finally {
      if (token === run.current) setCapturing(false);
    }
  }

  async function follow(created: Payment, current: Intent, token: number) {
    const started = Date.now();
    let latest = created;
    while (inFlight(latest.status)) {
      if (Date.now() - started >= readCapMs) { setStalled(true); return; }
      await sleep(pollMs);
      if (token !== run.current) return;
      try {
        // A read that never answers must not hold the loop past the cap.
        latest = await Promise.race([paymentsApi.getPayment(created.id, merchantId),
          sleep(READ_TIMEOUT_MS).then((): never => { throw new ApiError({ status: 0, error: 'Timeout', message: 'Status read timed out.', path: '', timestamp: '' }); })]);
        if (token !== run.current) return;
        record(latest);
      } catch (error) {
        if (token !== run.current) return;
        // A refused read (no session, no access, not found) will not succeed on retry; other failures are retried within the cap.
        if (!retryableStatus(statusOf(error))) { setReadError({ failure: error, retryable: false }); return; }
      }
    }
    refreshLists();
    // Auto-capture only the payment this page created in this lifetime, once, with one key.
    if (latest.status === 'AUTHORIZED' && current.mode === 'sale') {
      const key = generateIdempotencyKey();
      setCaptureKey(key);
      await capture(latest, key, token);
    }
  }

  async function pay() {
    if (busy.current || payment || payReason) return;
    let current = intent;
    if (!current) {
      current = {
        key: generateIdempotencyKey(), mode,
        body: { amountCents: amountCents!, currency: 'MYR', customerId: customerId.trim(), metadata: { orderId, source: 'checkout-simulator' } },
      };
      setIntent(current);
    }
    const token = run.current;
    busy.current = true;
    setPaying(true);
    setPayError(null);
    try {
      const created = await paymentsApi.createPayment(current.key, current.body, merchantId).finally(refreshLists);
      if (token !== run.current) return;
      record(created);
      await follow(created, current, token);
    } catch (error) {
      if (token !== run.current) return;
      setPayError({ failure: error, retryable: retryableStatus(statusOf(error)) });
      setLastResponse(error instanceof ApiError ? { status: error.status, error: error.errorName, code: error.code, message: error.message } : null);
    } finally {
      if (token === run.current) { busy.current = false; setPaying(false); }
    }
  }

  function retryCapture() {
    if (!payment || !captureKey || capturing || payment.status !== 'AUTHORIZED') return;
    void capture(payment, captureKey, run.current);
  }

  function newCheckout() {
    run.current++;
    busy.current = false;
    setIntent(null); setPayment(null); setSeen([]); setPaying(false); setStalled(false); setPayError(null);
    setCaptureKey(null); setCapturing(false); setCaptureError(null); setReadError(null); setLastResponse(null); setOrderId(newOrderId());
  }

  const status = describe();
  function describe(): { title: string; detail: string; tone: 'neutral' | 'progress' | 'good' | 'bad' } {
    if (!payment) {
      if (paying) return { title: t.checkout.processing, detail: t.checkout.states.creating, tone: 'progress' };
      if (payError) {
        const reason = errorText(payError.failure, t.checkout.payIncomplete);
        return payError.retryable
          ? { title: t.checkout.states.unconfirmed, detail: t.checkout.states.unconfirmedHelp(reason), tone: 'bad' }
          // A new checkout doesn't help a demo sandbox that has used up its actions.
          : { title: t.checkout.states.refused, tone: 'bad',
            detail: payError.failure instanceof ApiError && payError.failure.code === 'DEMO_ACTIONS_USED_UP' ? reason : t.checkout.states.refusedHelp(reason) };
      }
      return { title: t.checkout.states.ready, detail: payReason || t.checkout.states.readyHelp(amountText, merchantName), tone: 'neutral' };
    }
    switch (payment.status) {
      case 'CREATED':
      case 'PROCESSING':
        if (readError) return { title: t.checkout.states.unreadable, detail: t.checkout.states.unreadableHelp(errorText(readError.failure, t.checkout.readRefused)), tone: 'bad' };
        return stalled
          ? { title: t.checkout.states.stalled, detail: t.checkout.states.stalledHelp(Math.round(readCapMs / 1000)), tone: 'progress' }
          : { title: t.checkout.processing, detail: t.checkout.states.waiting, tone: 'progress' };
      case 'AUTHORIZED':
        if (captureError) {
          const detail = captureError.retryable ? t.checkout.states.captureRetryable : t.checkout.states.captureRefused;
          return { title: t.checkout.states.captureFailed, detail: detail(errorText(captureError.failure, t.checkout.captureIncomplete)), tone: 'bad' };
        }
        if (intent?.mode === 'sale') return { title: t.checkout.states.capturing, detail: t.checkout.states.capturingHelp, tone: 'progress' };
        return { title: t.checkout.states.authorized, detail: t.checkout.states.authorizedHelp, tone: 'good' };
      case 'CAPTURED':
        return { title: t.checkout.states.captured, detail: t.checkout.states.capturedHelp, tone: 'good' };
      case 'DECLINED':
        return { title: t.checkout.states.declined(payment.failureCode || 'DECLINED'), detail: failureText(payment) || t.checkout.states.declinedHelp, tone: 'bad' };
      case 'FAILED':
        return { title: t.checkout.states.failed(payment.failureCode || 'FAILED'), detail: failureText(payment) || t.checkout.states.failedHelp, tone: 'bad' };
      default:
        return { title: t.checkout.states.other(payment.status), detail: t.checkout.states.otherHelp, tone: 'neutral' };
    }
  }
  const toneClass = {
    neutral: 'border-slate-300 bg-slate-50 text-slate-800',
    progress: 'border-amber-400 bg-amber-50 text-amber-950',
    good: 'border-emerald-600 bg-emerald-50 text-emerald-950',
    bad: 'border-rose-500 bg-rose-50 text-rose-950',
  }[status.tone];
  const canPay = !payment && !paying && !payReason && (!payError || payError.retryable);
  const payLabel = payError?.retryable ? t.checkout.retryPay(amountText) : t.checkout.pay(amountText);
  const showRetryCapture = !!payment && payment.status === 'AUTHORIZED' && !!captureError?.retryable && !!captureKey;
  const locked = !!intent;

  const controls = (
    <Card title={t.checkout.controls} subtitle={t.checkout.controlsHelp}>
      <fieldset disabled={locked} className="space-y-5" aria-describedby={locked ? 'controls-locked' : undefined}>
        <Input label={t.checkout.orderAmount} inputMode="decimal" value={ringgit}
          onChange={(event) => setRinggit(isDemo() ? event.target.value.replace(/[^0-9.]/g, '') : event.target.value)}
          className="font-mono tabular-nums" helperText={t.checkout.orderAmountHelp} />
        <fieldset className="space-y-2">
          <legend className="mb-1.5 text-xs font-medium text-slate-300">{t.checkout.outcome}</legend>
          {SCENARIOS.map((item) => (
            <label key={item.id} className="flex min-h-11 cursor-pointer items-start gap-3 rounded-lg border border-slate-700 px-3 py-2 text-sm text-slate-200 has-[:checked]:border-emerald-500/70 has-[:checked]:bg-emerald-950/30">
              <input type="radio" name="scenario" value={item.id} checked={scenario === item.id} onChange={() => setScenario(item.id)}
                className={`mt-1 h-4 w-4 accent-emerald-600 ${focusRing} focus-visible:outline-amber-400`} />
              <span><span className="font-medium">{t.checkout.outcomes[item.id].label}</span><span className="block text-xs text-slate-400">{t.checkout.outcomes[item.id].detail}</span></span>
            </label>
          ))}
        </fieldset>
        <fieldset className="space-y-2">
          <legend className="mb-1.5 text-xs font-medium text-slate-300">{t.checkout.afterApproval}</legend>
          {([['sale', t.checkout.sale], ['authorize', t.checkout.authorizeOnly]] as const).map(([value, label]) => (
            <label key={value} className="flex min-h-11 cursor-pointer items-center gap-3 rounded-lg border border-slate-700 px-3 py-2 text-sm text-slate-200 has-[:checked]:border-emerald-500/70 has-[:checked]:bg-emerald-950/30">
              <input type="radio" name="mode" value={value} checked={mode === value} onChange={() => setMode(value)}
                className={`h-4 w-4 accent-emerald-600 ${focusRing} focus-visible:outline-amber-400`} />
              {label}
            </label>
          ))}
        </fieldset>
        {customers.length > 0
          ? <Select label={t.checkout.customer} value={customerId} onChange={(event) => setCustomerId(event.target.value)}
            options={customers.map((customer) => ({ value: customer.id, label: t.checkout.synthetic(customer.name) }))} />
          : <Input label={t.checkout.customerId} value={customerId} onChange={(event) => setCustomerId(event.target.value)}
            helperText={t.checkout.customerIdHelp} />}
      </fieldset>
      {locked && <p id="controls-locked" className="mt-4 text-xs text-slate-400">{t.checkout.locked}</p>}
    </Card>
  );
  const preview = (
    <section aria-labelledby="preview-title" className="space-y-2">
      <p id="preview-title" className="text-xs font-medium uppercase tracking-wider text-slate-400">{t.checkout.preview}</p>
      <div className="overflow-hidden rounded-2xl bg-white text-slate-900 shadow-xl">
        <p className="border-b border-amber-300 bg-amber-100 px-5 py-2 text-xs font-bold tracking-wide text-amber-900">
          {t.checkout.banner}
        </p>
        <div className="space-y-5 p-5">
          <div className="flex items-center gap-3">
            <img src="/logo.svg" alt="" className="h-9 w-9 shrink-0" />
            <div className="min-w-0">
              <p className="text-xs text-slate-600">{t.checkout.payTo}</p>
              <p className="truncate font-semibold">{merchantName}</p>
            </div>
          </div>
          <div>
            <p className="text-xs text-slate-600">{t.checkout.amount}</p>
            <p className="whitespace-nowrap text-4xl font-bold tabular-nums tracking-tight">{amountText}</p>
            <p className="mt-1 text-xs text-slate-600">{t.checkout.orderReference(<span className="font-mono text-slate-800">{intent?.body.metadata?.orderId as string || orderId}</span>)}</p>
          </div>
          <div className="rounded-xl border-2 border-slate-900 p-3">
            <p className="text-sm font-semibold">{t.checkout.instrument}</p>
            <p className="text-xs text-slate-600">{t.checkout.instrumentHelp}</p>
          </div>
          {!payment && (
            <div>
              <button type="button" onClick={() => void pay()} disabled={!canPay} aria-describedby={payReason ? 'pay-reason' : canPay ? undefined : 'checkout-status'}
                className={`min-h-12 w-full rounded-xl bg-slate-900 px-4 py-3 text-base font-semibold text-white hover:bg-slate-800 disabled:cursor-not-allowed disabled:bg-slate-500 ${focusRing} focus-visible:outline-blue-700`}>
                {paying ? t.checkout.processing : payLabel}
              </button>
              {payReason && <p id="pay-reason" className="mt-2 text-xs text-rose-800">{payReason}</p>}
            </div>
          )}
          <div id="checkout-status" role="status" aria-live="polite" className={`rounded-xl border-l-4 border px-4 py-3 ${toneClass}`}>
            <p className="font-semibold">{status.title}</p>
            <p className="mt-0.5 text-sm">{status.detail}</p>
          </div>
          {(payment || payError) && (
            <div className="flex flex-wrap gap-3">
              {showRetryCapture && (
                <button type="button" onClick={retryCapture} disabled={capturing}
                  className={`min-h-11 rounded-lg bg-slate-900 px-4 text-sm font-semibold text-white disabled:bg-slate-400 ${focusRing} focus-visible:outline-blue-700`}>
                  {t.checkout.retryCapture}
                </button>
              )}
              {payment && (
                <Link to={`/payments/${payment.id}`}
                  className={`inline-flex min-h-11 items-center rounded-lg border border-slate-400 px-4 text-sm font-semibold text-slate-900 hover:bg-slate-100 ${focusRing} focus-visible:outline-blue-700`}>
                  {t.checkout.manage}
                </Link>
              )}
              <button type="button" onClick={newCheckout} disabled={paying && !payment} aria-describedby={paying && !payment ? 'checkout-status' : undefined}
                className={`min-h-11 rounded-lg border border-slate-400 px-4 text-sm font-semibold text-slate-900 hover:bg-slate-100 disabled:opacity-50 ${focusRing} focus-visible:outline-blue-700`}>
                {t.checkout.newCheckout}
              </button>
            </div>
          )}
        </div>
      </div>
    </section>
  );

  return (
    <div className="space-y-6">
      <div>
        <h1 className="text-2xl font-bold text-slate-100">{t.checkout.title}</h1>
        {/* On a phone it would push the Pay button off the first screen, and the demo's start page has already said it. */}
        <p className={`mt-1 max-w-prose text-sm text-slate-400 ${isDemo() ? 'max-sm:hidden' : ''}`}>
          {t.checkout.intro}
        </p>
      </div>

      <div className="grid grid-cols-1 gap-6 min-[900px]:grid-cols-2">
        {/* On a phone, a visitor of the demo would have to look for the Pay button below all the options. */}
        {isDemo() ? <>{preview}{controls}</> : <>{controls}{preview}</>}
      </div>

      {payment && (
        <Card title={t.checkout.result} subtitle={t.checkout.resultHelp}>
          <div className="flex flex-wrap items-center gap-3 text-sm text-slate-300">
            <PaymentStatusBadge status={payment.status} />
            <span className="font-mono tabular-nums text-slate-100">{formatCentsToCurrency(payment.amountCents, payment.currency)}</span>
            <span className="break-all font-mono text-xs text-slate-400">{payment.id}</span>
            {payment.gatewayReference && <span className="font-mono text-xs text-slate-400">{t.checkout.gatewayReference(payment.gatewayReference)}</span>}
          </div>
          <h3 className="mt-5 text-sm font-semibold text-slate-200">{t.checkout.seen}</h3>
          <ol className="mt-2 space-y-1 text-sm text-slate-300">
            {seen.map((item) => <li key={item.status + item.at.getTime()}><span className="font-mono">{item.status}</span> <span className="text-slate-400">{t.checkout.seenAt(formatTime(item.at))}</span></li>)}
          </ol>
          <p className="mt-3 text-xs text-slate-400">{t.checkout.ledgerEntries(<Link to="/ledger" className="text-emerald-300 underline">{t.checkout.ledger}</Link>)}</p>
        </Card>
      )}

      {intent && (
        <details className="rounded-xl border border-slate-700/80 bg-slate-800/80 p-5 text-sm text-slate-300">
          <summary className={`min-h-11 cursor-pointer py-2 font-semibold text-slate-100 ${focusRing} focus-visible:outline-amber-400`}>{t.checkout.developer}</summary>
          <dl className="mt-3 space-y-3 font-mono text-xs">
            <div><dt className="text-slate-400">{t.checkout.request}</dt><dd>POST /v1/payments</dd></div>
            <div><dt className="text-slate-400">Idempotency-Key</dt><dd className="break-all">{intent.key}</dd></div>
            {captureKey && <div><dt className="text-slate-400">{t.checkout.captureKey}</dt><dd className="break-all">{captureKey}</dd></div>}
            <div><dt className="text-slate-400">{t.checkout.body}</dt><dd><pre tabIndex={0} className="overflow-x-auto rounded bg-slate-950 p-3">{JSON.stringify(intent.body, null, 2)}</pre></dd></div>
            <div><dt className="text-slate-400">{t.checkout.lastResponse}</dt><dd><pre tabIndex={0} className="overflow-x-auto rounded bg-slate-950 p-3">{JSON.stringify(lastResponse, null, 2)}</pre></dd></div>
          </dl>
        </details>
      )}
    </div>
  );
};
