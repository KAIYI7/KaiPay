import React, { useState } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { InvitationNotSentError, useAuth } from '../../context/AuthContext';
import { Messages } from '../../i18n/en';
import { useLanguage } from '../../i18n/language';
import { LanguageSwitch } from '../../i18n/LanguageSwitch';
import { ApiError } from '../../models/api';

/** The server's rule (PasswordRules): at least 12 characters, at most 72 UTF-8 bytes, no NUL. */
export function acceptablePassword(value: string) {
  return value.length >= 12 && !value.includes('\0') && new TextEncoder().encode(value).length <= 72;
}

/** What went wrong: one of this page's own texts, or the server's answer. */
interface Problem { reason: keyof Messages['setup']['problems'] | ApiError; trySigningIn: boolean }

function problem(failure: unknown): Problem {
  if (failure instanceof InvitationNotSentError) return { reason: failure.reason, trySigningIn: false };
  if (failure instanceof ApiError && [400, 409, 429].includes(failure.status)) return { reason: failure, trySigningIn: false };
  if (failure instanceof ApiError && failure.status === 422) return { reason: failure, trySigningIn: true };
  if (failure instanceof ApiError && [401, 403].includes(failure.status)) {
    return { reason: 'refused', trySigningIn: false };
  }
  // The answer was lost, so the account may already exist, and sending again would then be refused.
  return { reason: 'uncertain', trySigningIn: true };
}

/**
 * Signed out only. The code stays in this form's state. The form is not rebuilt when the window regains focus, so it
 * survives switching to another app to copy the code; signing in or out in another tab does empty it.
 */
export function SetupPage() {
  const { acceptInvitation, transitioning } = useAuth();
  const { t, errorText } = useLanguage();
  const navigate = useNavigate();
  const [username, setUsername] = useState('');
  const [code, setCode] = useState('');
  const [password, setPassword] = useState('');
  const [repeat, setRepeat] = useState('');
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<Problem | null>(null);
  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    const local = !username.trim() || !code.trim() ? 'missing' :
      password !== repeat ? 'different' :
        !acceptablePassword(password) ? 'unacceptable' : null;
    if (local) { setError({ reason: local, trySigningIn: false }); return; }
    setPending(true); setError(null);
    try {
      // Invited usernames are always lowercase, so a capital typed by habit is not a mismatch.
      await acceptInvitation(username.trim().toLowerCase(), code, password);
      navigate('/', { replace: true });
    } catch (failure) {
      const next = problem(failure);
      if (failure instanceof ApiError && failure.status === 400) { setPassword(''); setRepeat(''); }
      setError(next);
      setPending(false);
    }
  };
  const field = 'block w-full bg-slate-800 p-2 rounded';
  return <main className="min-h-screen bg-slate-950 text-slate-100 grid place-items-center p-6">
    <form className="max-w-sm w-full space-y-4" onSubmit={(event) => void submit(event)} noValidate>
      <LanguageSwitch />
      <h1 className="text-2xl font-semibold">{t.setup.title}</h1>
      <p className="text-sm text-slate-400">{t.setup.intro}</p>
      {error && <div role="alert" className="space-y-1 text-rose-300"><p>{error.reason instanceof ApiError ? errorText(error.reason) : t.setup.problems[error.reason]}</p>
        {error.trySigningIn && <p className="text-slate-300">
          {t.setup.mayExist(<Link className="text-emerald-400 underline" to="/">{t.setup.signIn}</Link>)}</p>}</div>}
      <label className="block">{t.setup.username}<input className={field} name="username" autoComplete="username" autoCapitalize="none" spellCheck={false}
        value={username} onChange={(e) => setUsername(e.target.value)} /></label>
      <label className="block">{t.setup.code}<input className={`${field} font-mono`} name="code" autoComplete="one-time-code" autoCapitalize="none"
        spellCheck={false} aria-describedby="setup-code-help" value={code} onChange={(e) => setCode(e.target.value)} /></label>
      <p id="setup-code-help" className="text-xs text-slate-400 -mt-2">{t.setup.codeHelp}</p>
      <label className="block">{t.setup.password}<input className={field} name="password" type="password" autoComplete="new-password"
        aria-describedby="setup-password-help" value={password} onChange={(e) => setPassword(e.target.value)} /></label>
      <p id="setup-password-help" className="text-xs text-slate-400 -mt-2">{t.setup.passwordHelp}</p>
      <label className="block">{t.setup.repeat}<input className={field} name="repeat" type="password" autoComplete="new-password"
        value={repeat} onChange={(e) => setRepeat(e.target.value)} /></label>
      <div className="flex flex-wrap items-center gap-4">
        <button className="bg-emerald-700 rounded px-4 py-2" disabled={pending || transitioning}>{pending ? t.setup.pending : t.setup.submit}</button>
        <Link className="text-sm text-emerald-400 underline" to="/">{t.setup.back}</Link></div>
    </form>
  </main>;
}
