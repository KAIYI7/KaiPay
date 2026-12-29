import React, { useState } from 'react';
import { useAuth } from '../../context/AuthContext';
import { LanguageSwitch } from '../../i18n/LanguageSwitch';
import { useLanguage } from '../../i18n/language';
import { ApiError } from '../../models/api';
/** Too many tries, no answer, or a server that failed: these say nothing about the username or the password. */
const notRefused = (error: unknown) => error instanceof ApiError && ![400, 401, 403].includes(error.status);
export function LoginPage() {
  const { login, notice, transitioning, refresh } = useAuth();
  const { t, errorText } = useLanguage();
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [pending, setPending] = useState(false);
  const [failure, setFailure] = useState<{ reason: unknown } | null>(null);
  const submit = async (event: React.FormEvent) => {
    event.preventDefault(); setPending(true); setFailure(null);
    try { await login(username, password); }
    catch (reason) { setFailure({ reason }); }
    finally { setPassword(''); setPending(false); }
  };
  // No form: this does not mean that anyone was signed out, and signing in would not work now either.
  if (notice === 'unavailable') return <main className="min-h-screen bg-slate-950 text-slate-100 grid place-items-center p-6">
    <div className="max-w-sm w-full space-y-4">
      <LanguageSwitch />
      <img src="/logo.svg" alt="" className="h-12 w-12" />
      <h1 className="text-2xl font-semibold">{t.session.unavailable}</h1>
      <p role="status">{t.session.notices.unavailable}</p>
      <button className="bg-emerald-700 rounded px-4 py-2" disabled={transitioning} onClick={() => void refresh()}>{t.common.retry}</button>
    </div>
  </main>;
  return <main className="min-h-screen bg-slate-950 text-slate-100 grid place-items-center p-6">
    <form className="max-w-sm w-full space-y-4" onSubmit={submit}>
      <LanguageSwitch />
      <img src="/logo.svg" alt="" className="h-12 w-12" />
      <h1 className="text-2xl font-semibold">{t.signIn.title}</h1>
      <p className="text-sm text-slate-400">{t.signIn.simulated}</p>
      {notice && <p role="status">{t.session.notices[notice]}</p>}{failure && <p role="alert">{notRefused(failure.reason) ? errorText(failure.reason) : t.signIn.failed}</p>}
      <label className="block">{t.signIn.username}<input className="block w-full bg-slate-800 p-2 rounded" name="username" autoComplete="username" required value={username} onChange={(e) => setUsername(e.target.value)} /></label>
      <label className="block">{t.signIn.password}<input className="block w-full bg-slate-800 p-2 rounded" name="password" type="password" autoComplete="current-password" required value={password} onChange={(e) => setPassword(e.target.value)} /></label>
      <button className="bg-emerald-700 rounded px-4 py-2" disabled={pending || transitioning}>{pending ? t.signIn.pending : t.signIn.submit}</button>
      <p className="text-sm text-slate-400">{t.signIn.haveCode} <a className="text-emerald-400 underline" href="/setup">{t.signIn.setPassword}</a></p>
    </form>
  </main>;
}
