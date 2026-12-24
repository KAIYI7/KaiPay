import { ReactNode, useEffect, useRef, useState } from 'react';
import { CircleCheck, CircleHelp, CircleX, Clock, LucideIcon } from 'lucide-react';
import { checkoutApi, CheckoutProblem, CheckoutState, CheckoutView } from '../../api/checkoutApi';
import { CopyButton } from '../../components/common/CopyButton';
import { useLanguage } from '../../i18n/language';
import { LanguageSwitch } from '../../i18n/LanguageSwitch';
import { formatCentsToCurrency } from '../../utils/formatters';

const POLL_MS = 2000;
/** 30 seconds of asking. After that the payer asks. */
const POLLS = 15;
const focusRing = 'focus-visible:outline focus-visible:outline-[3px] focus-visible:outline-offset-2 focus-visible:outline-blue-700';
const tones = {
  neutral: 'border-slate-300 bg-slate-50 text-slate-800',
  progress: 'border-amber-400 bg-amber-50 text-amber-950',
  good: 'border-emerald-600 bg-emerald-50 text-emerald-950',
  bad: 'border-rose-500 bg-rose-50 text-rose-950',
};
/** Refusals of Pay that already say how things stand. */
const refusals: Record<string, CheckoutState> = {
  CHECKOUT_EXPIRED: 'EXPIRED', CHECKOUT_CLOSED: 'CLOSED', CHECKOUT_AMOUNT_CHANGED: 'AMOUNT_CHANGED', CHECKOUT_UNCLEAR: 'UNCLEAR',
};

/**
 * What the page knows beside the last status. Only 'known' offers Pay.
 * 'lost': Pay was sent and no answer came. 'gone': the link opens nothing.
 */
type Phase = 'checking' | 'known' | 'paying' | 'busy' | 'lost' | 'gone';

const linkToken = () => window.location.hash.slice(1);

/** For a payer without an account. Another link in the same tab only changes the part after #, which reloads nothing. */
export function PayPage() {
  const { t } = useLanguage();
  const [token, setToken] = useState(linkToken);
  useEffect(() => {
    const changed = () => setToken(linkToken());
    window.addEventListener('hashchange', changed);
    return () => window.removeEventListener('hashchange', changed);
  }, []);
  return <main className="mx-auto min-h-screen w-full max-w-4xl px-4 py-6 sm:py-12">
    <div className="overflow-hidden rounded-2xl bg-white text-slate-900 shadow-xl">
      <p className="border-b border-amber-300 bg-amber-100 px-5 py-2 text-xs font-bold tracking-wide text-amber-900">{t.checkout.banner}</p>
      <PayLink key={token} token={token} />
    </div>
    <div className="mt-4 flex justify-end"><LanguageSwitch /></div>
  </main>;
}

function PayLink({ token }: { token: string }) {
  const { t, formatDate } = useLanguage();
  const [phase, setPhase] = useState<Phase>('checking');
  const [view, setView] = useState<CheckoutView | null>(null);
  /** A press of Pay got no answer, so a payment may still arrive. */
  const [unanswered, setUnanswered] = useState(false);
  const [slow, setSlow] = useState(false);
  const [left, setLeft] = useState(0);
  const actions = useRef({ pay: () => {}, check: () => {} });
  const heading = useRef<HTMLHeadingElement>(null);
  const status = useRef<HTMLParagraphElement>(null);
  const form = useRef<HTMLDivElement>(null);
  const moveFocus = useRef(false);

  useEffect(() => {
    // One question at a time. Starting another, or leaving, makes the answer to the earlier one worthless.
    let current = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;
    let polls = 0;
    let failures = 0;
    let deadline: number | null = null;
    let paying = false;
    let last: CheckoutView | null = null;
    /** As the state above, for the code in here. */
    let open = false;
    /** The status can still change, so it is worth asking again when somebody looks. */
    let waiting = false;
    /** Pay got no answer, and no status has arrived since. */
    let lost = false;

    const later = (ms: number) => { clearTimeout(timer); timer = setTimeout(() => void read(), ms); };
    const start = () => { clearTimeout(timer); current.abort(); current = new AbortController(); return current.signal; };

    const noAnswer = () => { open = true; setUnanswered(true); };
    /** What is about to disappear can hold the focus, which then belongs to what takes its place. */
    const keepFocus = () => { moveFocus.current ||= !!form.current?.contains(document.activeElement); };

    function show(next: CheckoutView) {
      failures = 0;
      deadline = null;
      last = next;
      if (open && ['EXPIRED', 'CLOSED'].includes(next.state) && ++polls < POLLS) {
        // Too early to say that no payment arrived: the press without an answer can still be on its way.
        lost = true;
        waiting = true;
        setView(next);
        setPhase('lost');
        later(POLL_MS);
        return;
      }
      waiting = false;
      lost = false;
      keepFocus();
      setView(next);
      setPhase('known');
      if (next.state === 'READY') {
        // Counted from the server's answer with a clock that nobody sets, so a wrong time on this device changes nothing.
        deadline = performance.now() + next.secondsLeft * 1000;
        setLeft(next.secondsLeft);
        waiting = true;
        later(next.secondsLeft * 1000);
      } else if (next.state === 'PROCESSING') {
        waiting = true;
        if (++polls < POLLS) later(POLL_MS);
        else setSlow(true);
      }
    }
    function failed(failure: unknown) {
      const problem = failure instanceof CheckoutProblem ? failure : new CheckoutProblem(null);
      deadline = null;
      if (problem.code === 'CHECKOUT_NOT_FOUND') { waiting = false; keepFocus(); setPhase('gone'); return; }
      waiting = true;
      setPhase(lost ? 'lost' : 'busy');
      later(Math.min((problem.retryAfterSeconds ?? 2 ** ++failures) * 1000, 60_000));
    }
    async function read() {
      // Asked again as soon as somebody looks.
      if (document.hidden) return;
      const signal = start();
      try {
        const next = await checkoutApi.read(token, signal);
        if (!signal.aborted) show(next);
      } catch (failure) {
        if (!signal.aborted) failed(failure);
      }
    }
    async function pay() {
      if (paying) return;
      paying = true;
      moveFocus.current = true;
      polls = 0;
      deadline = null;
      const signal = start();
      setPhase('paying');
      try {
        const next = await checkoutApi.pay(token, signal);
        if (!signal.aborted) show(next);
      } catch (failure) {
        if (signal.aborted) return;
        const code = failure instanceof CheckoutProblem ? failure.code : null;
        if (code && refusals[code] && last) {
          show({ ...last, state: refusals[code] });
        } else if (code === 'RATE_LIMITED' || code === 'CHECKOUT_NOT_FOUND') {
          failed(failure);
        } else {
          // It may have arrived. The status decides whether Pay comes back.
          noAnswer();
          setPhase('lost');
          lost = true;
          waiting = true;
          void read();
        }
      } finally {
        paying = false;
      }
    }
    function check() {
      polls = 0;
      waiting = true;
      setSlow(false);
      setPhase('checking');
      void read();
    }
    const looked = () => { if (!document.hidden && waiting && !paying) void read(); };
    // Browsers can bring a page back exactly as it was left, with a Pay button from another time.
    const restored = (event: PageTransitionEvent) => {
      if (!event.persisted) return;
      if (paying) noAnswer();
      paying = false;
      check();
    };
    const ticking = setInterval(() => {
      if (deadline !== null) setLeft(Math.max(0, Math.ceil((deadline - performance.now()) / 1000)));
    }, 1000);
    document.addEventListener('visibilitychange', looked);
    window.addEventListener('pageshow', restored);
    actions.current = { pay: () => void pay(), check };
    if (/^[\w-]{43}$/.test(token)) { waiting = true; void read(); } else setPhase('gone');
    return () => {
      clearInterval(ticking);
      clearTimeout(timer);
      current.abort();
      document.removeEventListener('visibilitychange', looked);
      window.removeEventListener('pageshow', restored);
    };
  }, [token]);

  const state = phase === 'known' ? view!.state : null;
  const gone = phase === 'gone';
  const outcome = state && !['READY', 'PROCESSING'].includes(state) ? outcomes[state as keyof typeof outcomes] : null;
  useEffect(() => { if ((outcome || gone) && moveFocus.current) heading.current?.focus(); }, [outcome, gone]);

  if (gone) return <section className="space-y-3 p-5 sm:p-8">
    <Clock aria-hidden="true" className="h-8 w-8 text-slate-600" />
    <h1 ref={heading} tabIndex={-1} role="status" className="text-xl font-bold focus:outline-none">{t.pay.gone}</h1>
    <p className="text-sm text-slate-700">{t.pay.goneHelp}</p>
  </section>;
  if (!view) return <h1 role="status" className="p-5 text-base font-semibold sm:p-8">{phase === 'busy' ? t.pay.busy : t.pay.checking}</h1>;

  const amount = formatCentsToCurrency(view.amountCents, view.currency);
  const reference = <span className="inline-flex items-center gap-1">
    <span className="font-mono">{view.reference}</span>
    <CopyButton text={view.reference} label={t.pay.copyReference} className={`min-h-11 min-w-11 justify-center text-slate-700 hover:bg-slate-100 hover:text-slate-900 ${focusRing}`} />
  </span>;

  // Not "without paying": a press of Pay from before a reload can still be on its way.
  const back = view.returnUrl && <a href={view.returnUrl} rel="noreferrer"
    className={`flex min-h-12 w-full items-center justify-center rounded-xl border border-slate-400 px-4 py-3 text-center text-base font-semibold hover:bg-slate-100 ${focusRing}`}>{t.pay.back(view.merchantName)}</a>;

  if (outcome) {
    const Icon = outcome.icon;
    return <section className="mx-auto max-w-lg space-y-5 p-5 sm:p-8">
      <div role="status" className={`rounded-xl border-l-4 border px-4 py-3 ${tones[outcome.tone]}`}>
        <Icon aria-hidden="true" className="h-8 w-8" />
        <h1 ref={heading} tabIndex={-1} className="mt-2 text-xl font-bold focus:outline-none">{t.pay.outcomes[outcome.text].title}</h1>
        <p className="mt-1 text-sm">{unanswered && ['EXPIRED', 'CLOSED'].includes(view.state) ? t.pay.goneHelp : t.pay.outcomes[outcome.text].help}</p>
      </div>
      <dl className="divide-y divide-slate-200 text-sm">
        <Row label={t.checkout.amount}><span className="text-lg font-bold tabular-nums">{amount}</span></Row>
        <Row label={t.checkout.payTo}>{view.merchantName}</Row>
        <Row label={t.pay.reference}>{reference}</Row>
        {view.changedAt && <Row label={t.pay.time}><time dateTime={view.changedAt}>{formatDate(view.changedAt)}</time></Row>}
        {view.changedAt && <Row label={t.pay.method}>{t.checkout.instrument}</Row>}
      </dl>
      {back ?? <p className="text-sm text-slate-700">{t.pay.close}</p>}
    </section>;
  }

  const canPay = state === 'READY';
  const processing = phase === 'paying' || view.state === 'PROCESSING';
  const message = phase === 'busy' ? t.pay.busy : phase === 'lost' ? t.pay.lost : phase === 'checking' ? t.pay.checking :
    phase === 'paying' ? t.checkout.processing : processing ? (slow ? t.pay.slow : t.checkout.processing) : unanswered ? t.pay.again : t.pay.ready;
  return <div ref={form} className="grid min-[720px]:grid-cols-2">
    <section className="space-y-5 border-b border-slate-200 p-5 sm:p-8 min-[720px]:border-b-0 min-[720px]:border-r">
      <div className="flex items-center gap-3">
        <div aria-hidden="true" className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg bg-emerald-700 font-bold text-white">K</div>
        <div className="min-w-0">
          <p className="text-xs text-slate-600">{t.checkout.payTo}</p>
          <h1 className="font-semibold">{view.merchantName}</h1>
        </div>
      </div>
      <div>
        <p className="text-xs text-slate-600">{t.checkout.amount}</p>
        <p className="text-3xl font-bold tabular-nums tracking-tight sm:text-4xl">{amount}</p>
      </div>
      <div className="text-sm">
        <p className="text-xs text-slate-600">{t.pay.reference}</p>
        {reference}
      </div>
      {canPay && <p className="flex items-center gap-2 text-sm tabular-nums text-slate-700">
        <Clock aria-hidden="true" className="h-4 w-4 shrink-0" />
        {t.pay.timeLeft(`${Math.floor(left / 60)}:${String(left % 60).padStart(2, '0')}`)}
      </p>}
      {/* Heard twice, not every second. */}
      <p aria-live="polite" className="sr-only">{!canPay || left > 300 ? '' : left > 60 ? t.pay.fiveMinutes : t.pay.oneMinute}</p>
    </section>
    <section className="space-y-5 p-5 sm:p-8">
      <div className="rounded-xl border-2 border-slate-900 p-3">
        <p className="text-sm font-semibold">{t.checkout.instrument}</p>
        <p className="text-xs text-slate-600">{t.checkout.instrumentHelp}</p>
      </div>
      {/* Not the disabled attribute: that would take the focus away from somebody who just pressed it. */}
      <button type="button" aria-disabled={!canPay} aria-describedby="pay-status" onClick={() => { if (canPay) actions.current.pay(); }}
        className={`min-h-12 w-full rounded-xl bg-slate-900 px-4 py-3 text-base font-semibold text-white hover:bg-slate-800 aria-disabled:cursor-not-allowed aria-disabled:bg-slate-500 ${focusRing}`}>
        {processing ? t.checkout.processing : t.checkout.pay(amount)}
      </button>
      <p ref={status} id="pay-status" role="status" tabIndex={-1}
        className={`rounded-xl border-l-4 border px-4 py-3 text-sm focus:outline-none ${tones[canPay && !unanswered ? 'neutral' : 'progress']}`}>{message}</p>
      {slow && processing && <button type="button" onClick={() => { status.current?.focus(); actions.current.check(); }}
        className={`min-h-11 rounded-lg border border-slate-400 px-4 text-sm font-semibold hover:bg-slate-100 ${focusRing}`}>{t.pay.checkAgain}</button>}
      {back}
    </section>
  </div>;
}

function Row({ label, children }: { label: string; children: ReactNode }) {
  return <div className="flex flex-wrap items-center justify-between gap-x-4 gap-y-1 py-3">
    <dt className="text-slate-600">{label}</dt><dd className="min-w-0 font-medium">{children}</dd>
  </div>;
}

const outcomes: Record<Exclude<CheckoutState, 'READY' | 'PROCESSING'>, { text: 'approved' | 'declined' | 'failed' | 'expired' | 'closed' | 'amountChanged' | 'unclear'; tone: keyof typeof tones; icon: LucideIcon }> = {
  APPROVED: { text: 'approved', tone: 'good', icon: CircleCheck },
  DECLINED: { text: 'declined', tone: 'bad', icon: CircleX },
  FAILED: { text: 'failed', tone: 'bad', icon: CircleX },
  EXPIRED: { text: 'expired', tone: 'neutral', icon: Clock },
  CLOSED: { text: 'closed', tone: 'neutral', icon: CircleX },
  AMOUNT_CHANGED: { text: 'amountChanged', tone: 'neutral', icon: CircleX },
  UNCLEAR: { text: 'unclear', tone: 'neutral', icon: CircleHelp },
};
