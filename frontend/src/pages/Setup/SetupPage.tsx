import React, { useState } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { InvitationNotSentError, useAuth } from '../../context/AuthContext';
import { ApiError } from '../../models/api';

/** The server's rule (PasswordRules): at least 12 characters, at most 72 UTF-8 bytes, no NUL. */
export function acceptablePassword(value: string) {
  return value.length >= 12 && !value.includes('\0') && new TextEncoder().encode(value).length <= 72;
}

interface Problem { message: string; trySigningIn: boolean }

function problem(failure: unknown): Problem {
  if (failure instanceof InvitationNotSentError) return { message: failure.message, trySigningIn: false };
  if (failure instanceof ApiError && [400, 409, 429].includes(failure.status)) return { message: failure.message, trySigningIn: false };
  if (failure instanceof ApiError && failure.status === 422) return { message: failure.message, trySigningIn: true };
  if (failure instanceof ApiError && [401, 403].includes(failure.status)) {
    return { message: 'The form was refused before it was read. Reload the page and send it again.', trySigningIn: false };
  }
  // The answer was lost, so the account may already exist, and sending again would then be refused.
  return { message: 'KaiPay could not confirm whether your account was created.', trySigningIn: true };
}

/**
 * Signed out only. The code stays in this form's state. The form is not rebuilt when the window regains focus, so it
 * survives switching to another app to copy the code; signing in or out in another tab does empty it.
 */
export function SetupPage() {
  const { acceptInvitation, transitioning } = useAuth();
  const navigate = useNavigate();
  const [username, setUsername] = useState('');
  const [code, setCode] = useState('');
  const [password, setPassword] = useState('');
  const [repeat, setRepeat] = useState('');
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<Problem | null>(null);
  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    const local = !username.trim() || !code.trim() ? 'Enter your username and the setup code.' :
      password !== repeat ? 'The two passwords are different.' :
        !acceptablePassword(password) ? 'Choose a password of at least 12 characters and at most 72 bytes.' : '';
    if (local) { setError({ message: local, trySigningIn: false }); return; }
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
      <h1 className="text-2xl font-semibold">Set your password</h1>
      <p className="text-sm text-slate-400">Use the username and setup code an administrator gave you. The code works once, for 24 hours.
        Simulated payments only.</p>
      {error && <div role="alert" className="space-y-1 text-rose-300"><p>{error.message}</p>
        {error.trySigningIn && <p className="text-slate-300">If you sent this form before, your account may already exist.
          {' '}<Link className="text-emerald-400 underline" to="/">Sign in</Link> with the password you chose.</p>}</div>}
      <label className="block">Username<input className={field} name="username" autoComplete="username" autoCapitalize="none" spellCheck={false}
        value={username} onChange={(e) => setUsername(e.target.value)} /></label>
      <label className="block">Setup code<input className={`${field} font-mono`} name="code" autoComplete="one-time-code" autoCapitalize="none"
        spellCheck={false} aria-describedby="setup-code-help" value={code} onChange={(e) => setCode(e.target.value)} /></label>
      <p id="setup-code-help" className="text-xs text-slate-400 -mt-2">32 letters and digits. Spaces, hyphens and capitals don't matter.</p>
      <label className="block">New password<input className={field} name="password" type="password" autoComplete="new-password"
        aria-describedby="setup-password-help" value={password} onChange={(e) => setPassword(e.target.value)} /></label>
      <p id="setup-password-help" className="text-xs text-slate-400 -mt-2">At least 12 characters.</p>
      <label className="block">Repeat the new password<input className={field} name="repeat" type="password" autoComplete="new-password"
        value={repeat} onChange={(e) => setRepeat(e.target.value)} /></label>
      <div className="flex flex-wrap items-center gap-4">
        <button className="bg-emerald-700 rounded px-4 py-2" disabled={pending || transitioning}>{pending ? 'Setting your password...' : 'Set password'}</button>
        <Link className="text-sm text-emerald-400 underline" to="/">Back to sign in</Link></div>
    </form>
  </main>;
}
