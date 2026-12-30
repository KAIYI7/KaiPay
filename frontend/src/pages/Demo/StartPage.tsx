import { useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { DemoStrip } from '../../components/layout/DemoStrip';
import { newPaymentPath } from '../../config/demo';
import { useAuth } from '../../context/AuthContext';
import { LanguageSwitch } from '../../i18n/LanguageSwitch';
import { useLanguage } from '../../i18n/language';
import { useDemoFailure } from './useDemoFailure';

/** The public demo's way in, instead of the sign-in page. It asks for nothing. */
export function StartPage() {
  const { startDemo, notice, transitioning, refresh } = useAuth();
  const { t } = useLanguage();
  const navigate = useNavigate();
  const failureText = useDemoFailure();
  const [pending, setPending] = useState(false);
  const [failure, setFailure] = useState<unknown>(null);
  const start = async () => {
    setPending(true); setFailure(null);
    try { await startDemo(); navigate(newPaymentPath(), { replace: true }); }
    catch (error) { setFailure(error); }
    finally { setPending(false); }
  };
  // The visitor may still have a sandbox, so don't offer a new one before KaiPay can look.
  const unavailable = notice === 'unavailable' || notice === 'unverified';
  return <div className="min-h-screen bg-slate-950 text-slate-100 flex flex-col">
    <DemoStrip />
    <main className="flex-1 grid place-items-center p-6">
      {/* On a phone the steps are below the button, so that it is on the first screen. */}
      <div className="max-w-lg w-full flex flex-col space-y-4 sm:space-y-5">
        <div className="flex items-center justify-between">
          <img src="/logo.svg" alt="" className="h-12 w-12" />
          <LanguageSwitch />
        </div>
        <h1 className="text-3xl font-semibold">{unavailable ? t.session.unavailable : t.demo.title}</h1>
        {!unavailable && <>
          <p className="text-slate-300">{t.demo.intro}</p>
          <ol className="max-sm:order-last list-decimal pl-5 space-y-1 text-sm text-slate-300">
            {t.demo.steps.map((step) => <li key={step}>{step}</li>)}
          </ol>
        </>}
        <div className="rounded-xl border border-amber-500/60 bg-amber-950/40 p-4 text-sm text-amber-100">
          <p className="font-semibold">{t.demo.noticeTitle}</p>
          <p className="mt-1">{t.demo.notice}</p>
        </div>
        {notice && <p role="status">{(t.demo.notices as Partial<typeof t.session.notices>)[notice] ?? t.session.notices[notice]}</p>}
        {!!failure && !unavailable && <p role="alert" className="text-rose-300">{failureText(failure)}</p>}
        {unavailable
          ? <button className="min-h-12 w-full rounded-xl bg-emerald-700 px-4 font-semibold hover:bg-emerald-600" disabled={transitioning}
            onClick={() => void refresh()}>{t.common.retry}</button>
          : <button className="min-h-12 w-full rounded-xl bg-emerald-700 px-4 text-base font-semibold hover:bg-emerald-600 disabled:opacity-60"
            disabled={pending || transitioning} onClick={() => void start()}>{pending ? t.demo.starting : t.demo.start}</button>}
      </div>
    </main>
  </div>;
}
