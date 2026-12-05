import React, { useEffect, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { useQueryClient } from '@tanstack/react-query';
import { paymentsApi } from '../../api/paymentsApi';
import { DEV_MERCHANTS } from '../../config/devMerchants';
import { useMerchant } from '../../context/MerchantContext';
import { ApiError } from '../../models/api';
import { CreatePaymentRequest, Payment, PaymentStatus } from '../../models/payment';
import { Card } from '../../components/common/Card';
import { Input } from '../../components/common/Input';
import { Select } from '../../components/common/Select';
import { PaymentStatusBadge } from '../../components/payment/PaymentStatusBadge';
import { formatCentsToCurrency, generateIdempotencyKey } from '../../utils/formatters';
import { APPROVE_RULE, SCENARIOS, ScenarioId, scenarioAmount } from './scenarios';

type Mode = 'sale' | 'authorize';

/** One payment intent: the key and body are fixed when Pay is first pressed and reused for every retry. */
interface Intent {
  key: string;
  body: CreatePaymentRequest;
  mode: Mode;
}

interface Seen { status: PaymentStatus; at: Date }

const newOrderId = () => 'ORD-' + Math.floor(10000 + Math.random() * 90000);
const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));
const inFlight = (status: PaymentStatus) => status === 'CREATED' || status === 'PROCESSING';
const focusRing = 'focus-visible:outline focus-visible:outline-[3px] focus-visible:outline-offset-2';
// Outcome unknown or the server was busy with this key: retry with the same key and body. Any other 4xx means the
// server refused the request, so no payment exists under this key.
const retryableStatus = (status: number) => status === 0 || [408, 409, 425, 429].includes(status) || status >= 500;
const statusOf = (error: unknown) => error instanceof ApiError ? error.status : 0;
const READ_TIMEOUT_MS = 5000;

export const CheckoutSimulatorPage: React.FC<{ pollMs?: number; readCapMs?: number }> = (props) => {
  const { activeMerchant } = useMerchant();
  // A merchant switch starts a new page lifetime, so no intent or result crosses tenants.
  return <MerchantCheckoutSimulator key={activeMerchant.id} merchantId={activeMerchant.id}
    merchantName={activeMerchant.name} {...props} />;
};

const MerchantCheckoutSimulator: React.FC<{ merchantId: string; merchantName: string; pollMs?: number; readCapMs?: number }> = ({
  merchantId, merchantName, pollMs = 1000, readCapMs = 30000,
}) => {
  const queryClient = useQueryClient();
  const customers = DEV_MERCHANTS.find((merchant) => merchant.id === merchantId)?.defaultCustomers || [];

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
  const [payError, setPayError] = useState<{ message: string; retryable: boolean } | null>(null);
  const [captureKey, setCaptureKey] = useState<string | null>(null);
  const [capturing, setCapturing] = useState(false);
  const [captureError, setCaptureError] = useState<{ message: string; retryable: boolean } | null>(null);
  const [readError, setReadError] = useState<string | null>(null);
  const [lastResponse, setLastResponse] = useState<unknown>(null);

  // Results from an abandoned checkout (New checkout, unmount) are ignored.
  const run = useRef(0);
  const busy = useRef(false);
  useEffect(() => () => { run.current++; }, []);

  const amountCents = intent ? intent.body.amountCents : scenarioAmount(scenario, ringgit);
  const amountText = amountCents === null ? '—' : formatCentsToCurrency(amountCents, 'MYR');
  const payReason = intent ? null : amountCents === null ? APPROVE_RULE :
    !customerId.trim() ? 'Enter a synthetic customer ID for this merchant.' : null;

  const record = (next: Payment) => {
    setPayment(next);
    setLastResponse(next);
    setSeen((list) => list.length && list[list.length - 1].status === next.status ? list : [...list, { status: next.status, at: new Date() }]);
  };
  const refreshLists = () => {
    for (const queryKey of [['payments', merchantId], ['ledger-balance', merchantId], ['ledger-journals', merchantId]]) {
      void queryClient.invalidateQueries({ queryKey });
    }
  };

  async function capture(target: Payment, key: string, token: number) {
    setCapturing(true);
    setCaptureError(null);
    try {
      const captured = await paymentsApi.capturePayment(target.id, key, merchantId);
      if (token !== run.current) return;
      record(captured);
      refreshLists();
    } catch (error) {
      if (token !== run.current) return;
      setCaptureError({ message: (error as Error).message || 'The simulated capture did not complete.', retryable: retryableStatus(statusOf(error)) });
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
        if (!retryableStatus(statusOf(error))) { setReadError((error as Error).message || 'The status read was refused.'); return; }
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
      const created = await paymentsApi.createPayment(current.key, current.body, merchantId);
      if (token !== run.current) return;
      record(created);
      await follow(created, current, token);
    } catch (error) {
      if (token !== run.current) return;
      setPayError({ message: (error as Error).message || 'The request did not complete.', retryable: retryableStatus(statusOf(error)) });
      setLastResponse(error instanceof ApiError ? { status: error.status, error: error.errorName, message: error.message } : null);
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
      if (paying) return { title: 'Processing (simulated)…', detail: 'Creating the simulated payment.', tone: 'progress' };
      if (payError) return payError.retryable
        ? { title: 'Simulated payment not confirmed', detail: `${payError.message} Retry sends the same idempotency key, so it cannot create a second payment.`, tone: 'bad' }
        : { title: 'Simulated payment request refused', detail: `${payError.message} The server refused it, so no payment exists under this key. Start a new checkout to try again.`, tone: 'bad' };
      return { title: 'Ready', detail: payReason || `Pay ${amountText} to ${merchantName} · simulated.`, tone: 'neutral' };
    }
    switch (payment.status) {
      case 'CREATED':
      case 'PROCESSING':
        if (readError) return { title: 'Simulated payment status unavailable', detail: `${readError} Open the payment page to check it.`, tone: 'bad' };
        return stalled
          ? { title: 'Still processing (simulated)', detail: `No result after ${Math.round(readCapMs / 1000)} s. The payment page keeps checking.`, tone: 'progress' }
          : { title: 'Processing (simulated)…', detail: 'Waiting for the simulated acquirer.', tone: 'progress' };
      case 'AUTHORIZED':
        if (captureError) return { title: 'Simulated payment authorized, not captured', detail: `Simulated capture failed: ${captureError.message}${captureError.retryable ? ' Retry capture uses the same key.' : ' Check the payment page before capturing.'}`, tone: 'bad' };
        if (intent?.mode === 'sale') return { title: 'Simulated payment approved · capturing (simulated)…', detail: 'Recording the simulated capture.', tone: 'progress' };
        return { title: 'Simulated payment approved · authorized, not captured', detail: 'Capture it from the payment page; a refund needs a captured payment.', tone: 'good' };
      case 'CAPTURED':
        return { title: 'Simulated payment approved · authorized and captured', detail: 'Recorded in the simulated ledger. No real money moved.', tone: 'good' };
      case 'DECLINED':
        return { title: `Simulated payment declined (${payment.failureCode || 'DECLINED'})`, detail: payment.failureMessage || 'The simulated acquirer declined it.', tone: 'bad' };
      case 'FAILED':
        return { title: `Simulated payment failed (${payment.failureCode || 'FAILED'})`, detail: payment.failureMessage || 'The simulated acquirer did not accept it.', tone: 'bad' };
      default:
        return { title: `Simulated payment status: ${payment.status}`, detail: 'See the payment page.', tone: 'neutral' };
    }
  }
  const toneClass = {
    neutral: 'border-slate-300 bg-slate-50 text-slate-800',
    progress: 'border-amber-400 bg-amber-50 text-amber-950',
    good: 'border-emerald-600 bg-emerald-50 text-emerald-950',
    bad: 'border-rose-500 bg-rose-50 text-rose-950',
  }[status.tone];
  const canPay = !payment && !paying && !payReason && (!payError || payError.retryable);
  const payLabel = payError?.retryable ? `Retry Pay ${amountText} · simulated` : `Pay ${amountText} · simulated`;
  const showRetryCapture = !!payment && payment.status === 'AUTHORIZED' && !!captureError?.retryable && !!captureKey;
  const locked = !!intent;

  return (
    <div className="space-y-6">
      <div>
        <h1 className="text-2xl font-bold text-slate-100">Checkout simulator</h1>
        <p className="mt-1 max-w-prose text-sm text-slate-400">
          Pay a simulated order the way a gateway checkout would, then manage the payment (query, capture, refund) on its payment page.
          Outcomes come from KaiPay's simulated acquirer; no real money moves.
        </p>
      </div>

      <div className="grid grid-cols-1 gap-6 min-[900px]:grid-cols-2">
        <Card title="Merchant test controls" subtitle="Your side of the checkout. The payer never sees these.">
          <fieldset disabled={locked} className="space-y-5" aria-describedby={locked ? 'controls-locked' : undefined}>
            <Input label="Order amount (RM)" inputMode="decimal" value={ringgit} onChange={(event) => setRinggit(event.target.value)}
              className="font-mono tabular-nums" helperText="Used by Approve. Other outcomes use their reserved amount." />
            <fieldset className="space-y-2">
              <legend className="mb-1.5 text-xs font-medium text-slate-300">Simulator outcome</legend>
              {SCENARIOS.map((item) => (
                <label key={item.id} className="flex min-h-11 cursor-pointer items-start gap-3 rounded-lg border border-slate-700 px-3 py-2 text-sm text-slate-200 has-[:checked]:border-emerald-500/70 has-[:checked]:bg-emerald-950/30">
                  <input type="radio" name="scenario" value={item.id} checked={scenario === item.id} onChange={() => setScenario(item.id)}
                    className={`mt-1 h-4 w-4 accent-emerald-600 ${focusRing} focus-visible:outline-amber-400`} />
                  <span><span className="font-medium">{item.label}</span><span className="block text-xs text-slate-400">{item.detail}</span></span>
                </label>
              ))}
            </fieldset>
            <fieldset className="space-y-2">
              <legend className="mb-1.5 text-xs font-medium text-slate-300">After approval</legend>
              {([['sale', 'Authorize and capture (sale)'], ['authorize', 'Authorize only']] as const).map(([value, label]) => (
                <label key={value} className="flex min-h-11 cursor-pointer items-center gap-3 rounded-lg border border-slate-700 px-3 py-2 text-sm text-slate-200 has-[:checked]:border-emerald-500/70 has-[:checked]:bg-emerald-950/30">
                  <input type="radio" name="mode" value={value} checked={mode === value} onChange={() => setMode(value)}
                    className={`h-4 w-4 accent-emerald-600 ${focusRing} focus-visible:outline-amber-400`} />
                  {label}
                </label>
              ))}
            </fieldset>
            {customers.length > 0
              ? <Select label="Synthetic customer" value={customerId} onChange={(event) => setCustomerId(event.target.value)}
                options={customers.map((customer) => ({ value: customer.id, label: `${customer.name} (synthetic)` }))} />
              : <Input label="Customer ID" value={customerId} onChange={(event) => setCustomerId(event.target.value)}
                helperText="A provisioned synthetic customer UUID of this merchant." />}
          </fieldset>
          {locked && <p id="controls-locked" className="mt-4 text-xs text-slate-400">Locked for this checkout so a retry sends the same request. Start a new checkout to change them.</p>}
        </Card>

        <section aria-labelledby="preview-title" className="space-y-2">
          <p id="preview-title" className="text-xs font-medium uppercase tracking-wider text-slate-400">Payer view · preview inside your merchant session · not a public page</p>
          <div className="overflow-hidden rounded-2xl bg-white text-slate-900 shadow-xl">
            <p className="border-b border-amber-300 bg-amber-100 px-5 py-2 text-xs font-bold tracking-wide text-amber-900">
              SIMULATED CHECKOUT · KaiPay test mode · no real money moves
            </p>
            <div className="space-y-5 p-5">
              <div className="flex items-center gap-3">
                <div aria-hidden="true" className="flex h-9 w-9 items-center justify-center rounded-lg bg-emerald-700 font-bold text-white">K</div>
                <div className="min-w-0">
                  <p className="text-xs text-slate-600">Pay to</p>
                  <p className="truncate font-semibold">{merchantName}</p>
                </div>
              </div>
              <div>
                <p className="text-xs text-slate-600">Amount</p>
                <p className="whitespace-nowrap text-4xl font-bold tabular-nums tracking-tight">{amountText}</p>
                <p className="mt-1 text-xs text-slate-600">Order reference <span className="font-mono text-slate-800">{intent?.body.metadata?.orderId as string || orderId}</span></p>
              </div>
              <div className="rounded-xl border-2 border-slate-900 p-3">
                <p className="text-sm font-semibold">KaiPay test instrument</p>
                <p className="text-xs text-slate-600">Simulated payment method · no card, wallet or bank details</p>
              </div>
              {!payment && (
                <div>
                  <button type="button" onClick={() => void pay()} disabled={!canPay} aria-describedby={payReason ? 'pay-reason' : canPay ? undefined : 'checkout-status'}
                    className={`min-h-12 w-full rounded-xl bg-slate-900 px-4 py-3 text-base font-semibold text-white hover:bg-slate-800 disabled:cursor-not-allowed disabled:bg-slate-500 ${focusRing} focus-visible:outline-blue-700`}>
                    {paying ? 'Processing (simulated)…' : payLabel}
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
                      Retry capture · simulated
                    </button>
                  )}
                  {payment && (
                    <Link to={`/payments/${payment.id}`}
                      className={`inline-flex min-h-11 items-center rounded-lg border border-slate-400 px-4 text-sm font-semibold text-slate-900 hover:bg-slate-100 ${focusRing} focus-visible:outline-blue-700`}>
                      Manage this payment (query, capture, refund)
                    </Link>
                  )}
                  <button type="button" onClick={newCheckout} disabled={paying && !payment} aria-describedby={paying && !payment ? 'checkout-status' : undefined}
                    className={`min-h-11 rounded-lg border border-slate-400 px-4 text-sm font-semibold text-slate-900 hover:bg-slate-100 disabled:opacity-50 ${focusRing} focus-visible:outline-blue-700`}>
                    New checkout
                  </button>
                </div>
              )}
            </div>
          </div>
        </section>
      </div>

      {payment && (
        <Card title="This simulated payment" subtitle="What this page saw. The payment page is the full record.">
          <div className="flex flex-wrap items-center gap-3 text-sm text-slate-300">
            <PaymentStatusBadge status={payment.status} />
            <span className="font-mono tabular-nums text-slate-100">{formatCentsToCurrency(payment.amountCents, payment.currency)}</span>
            <span className="break-all font-mono text-xs text-slate-400">{payment.id}</span>
            {payment.gatewayReference && <span className="font-mono text-xs text-slate-400">Gateway reference (simulated) {payment.gatewayReference}</span>}
          </div>
          <h3 className="mt-5 text-sm font-semibold text-slate-200">Statuses this page saw</h3>
          <ol className="mt-2 space-y-1 text-sm text-slate-300">
            {seen.map((item) => <li key={item.status + item.at.getTime()}><span className="font-mono">{item.status}</span> <span className="text-slate-400">at {item.at.toLocaleTimeString()}</span></li>)}
          </ol>
          <p className="mt-3 text-xs text-slate-400">Ledger entries are in <Link to="/ledger" className="text-emerald-300 underline">Ledger &amp; Accounts</Link>.</p>
        </Card>
      )}

      {intent && (
        <details className="rounded-xl border border-slate-700/80 bg-slate-800/80 p-5 text-sm text-slate-300">
          <summary className={`min-h-11 cursor-pointer py-2 font-semibold text-slate-100 ${focusRing} focus-visible:outline-amber-400`}>Developer details</summary>
          <dl className="mt-3 space-y-3 font-mono text-xs">
            <div><dt className="text-slate-400">Request</dt><dd>POST /v1/payments</dd></div>
            <div><dt className="text-slate-400">Idempotency-Key</dt><dd className="break-all">{intent.key}</dd></div>
            {captureKey && <div><dt className="text-slate-400">Capture Idempotency-Key</dt><dd className="break-all">{captureKey}</dd></div>}
            <div><dt className="text-slate-400">Body</dt><dd><pre className="overflow-x-auto rounded bg-slate-950 p-3">{JSON.stringify(intent.body, null, 2)}</pre></dd></div>
            <div><dt className="text-slate-400">Last response</dt><dd><pre className="overflow-x-auto rounded bg-slate-950 p-3">{JSON.stringify(lastResponse, null, 2)}</pre></dd></div>
          </dl>
        </details>
      )}
    </div>
  );
};
