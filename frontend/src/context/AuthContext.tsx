import React, { createContext, useContext, useEffect, useRef, useState } from 'react';
import { apiRequest, onUnauthorized, resetSessionTransport, setCsrfToken, StaleSessionError } from '../api/fetchClient';
import { Messages } from '../i18n/en';
import { isDemo } from '../config/demo';
import { ApiError } from '../models/api';

/** customer: the synthetic customer KaiPay created with the merchant, or null if there is none, as for the seeded merchants. */
export interface MerchantMembership { id: string; name: string; customer?: { id: string; name: string } | null }
export interface SessionUser { id: string; username: string; roles: string[]; merchants: MerchantMembership[] }
/** Which text of the dictionary to show on the sign-in page, if any. */
type Notice = keyof Messages['session']['notices'] | '';
interface AuthState {
  user: SessionUser | null;
  initializing: boolean;
  revision: number;
  /** Grows when the window regains focus and nothing about the signed-in user has changed. Pages stay, and read fresh data. */
  checks: number;
  /** Grows when the user signs out here. Every other end of a session can be followed by the same user signing in again. */
  signOuts: number;
  notice: Notice;
  transitioning: boolean;
  login: (username: string, password: string) => Promise<void>;
  logout: () => Promise<void>;
  /** Public demo only: a new sandbox and a session for it. If the server refuses, an earlier sandbox stays open. */
  startDemo: () => Promise<void>;
  /** Reads the session again, for example after an approval added a merchant. Rebuilds every page. */
  refresh: () => Promise<void>;
  /** Creates the account an administrator invited. It does not sign in, so it is not a session transition. */
  acceptInvitation: (username: string, code: string, password: string) => Promise<void>;
}
const AuthContext = createContext<AuthState | undefined>(undefined);
/** Accepting stopped before the form was sent, so nothing can have been created. */
export class InvitationNotSentError extends Error {
  constructor(public readonly reason: 'busy' | 'unreachable') { super(reason); }
}
/** KaiPay could not look the session up. This says nothing about the user or the password, and waiting helps. */
const isUnavailable = (error: unknown) => error instanceof ApiError && error.code === 'TEMPORARILY_UNAVAILABLE';
async function readCsrf(signal?: AbortSignal) {
  return apiRequest<{ token: string; headerName: string }>('/v1/auth/csrf', { authRequest: true, signal });
}
async function refreshCsrf() { setCsrfToken(await readCsrf()); }
async function readUser(signal?: AbortSignal) { return apiRequest<SessionUser>('/v1/auth/me', { authRequest: true, signal }); }

export function AuthProvider({ children }: { children: React.ReactNode }) {
  const [user, setUser] = useState<SessionUser | null>(null);
  const [initializing, setInitializing] = useState(true);
  const [revision, setRevision] = useState(0);
  const [checks, setChecks] = useState(0);
  const [signOuts, setSignOuts] = useState(0);
  const [notice, setNotice] = useState<Notice>('');
  const [transitioning, setTransitioning] = useState(false);
  const currentUser = useRef<SessionUser | null>(null);
  const hadUser = useRef(false);
  const lifetime = useRef(0);
  const mounted = useRef(false);
  const transition = useRef(false);
  const remoteTransition = useRef(false);
  const channel = useRef<BroadcastChannel | null>(null);
  const clearIdentity = (next: Notice = '') => {
    lifetime.current++;
    resetSessionTransport();
    currentUser.current = null;
    setUser(null);
    setRevision((value) => value + 1);
    setNotice(next);
  };
  const restoreIdentity = (identity: SessionUser) => {
    hadUser.current = true;
    currentUser.current = identity;
    setUser(identity);
  };
  const notifyTransition = (phase: 'begin' | 'complete') => {
    // Deliberately no user IDs, cookies, credentials or tokens in this channel.
    channel.current?.postMessage({ phase });
  };
  const revalidate = async (bootstrap = false) => {
    if (transition.current || remoteTransition.current) return;
    // Shared cookies may now belong to another tab's principal. Hide/fence old
    // views before any asynchronous network check rather than while awaiting it.
    clearIdentity();
    setInitializing(true);
    const requestLifetime = lifetime.current;
    try {
      await refreshCsrf();
      if (requestLifetime !== lifetime.current || !mounted.current) return;
      const identity = await readUser();
      if (requestLifetime === lifetime.current && mounted.current) restoreIdentity(identity);
    } catch (error) {
      if (requestLifetime !== lifetime.current || !mounted.current) return;
      setNotice(error instanceof ApiError && error.status === 401 ?
        (bootstrap || (isDemo() && !hadUser.current) ? '' : 'expired') :
        isUnavailable(error) ? 'unavailable' : 'unverified');
    } finally {
      if (requestLifetime === lifetime.current && mounted.current) setInitializing(false);
    }
  };
  // The window regained focus, but the page was on screen all along. Hiding it first would protect little, and would
  // swallow the click that brought the focus back. So check first, for at most 5 seconds, and leave the page alone if
  // nothing about the user has changed. Until then it keeps its old token, which the server refuses in any other session.
  const recheck = async () => {
    if (transition.current || remoteTransition.current) return;
    const requestLifetime = lifetime.current;
    const obsolete = () => !mounted.current || requestLifetime !== lifetime.current;
    try {
      const limit = AbortSignal.timeout(5000);
      // The token before the user: one read afterwards could already belong to the next user.
      const token = await readCsrf(limit);
      const identity = await readUser(limit);
      if (obsolete()) return;
      if (JSON.stringify(identity) === JSON.stringify(currentUser.current)) {
        setCsrfToken(token);
        setChecks((value) => value + 1);
        return;
      }
    } catch { if (obsolete()) return; }
    // Someone else, another role or merchant, nobody, or no answer: hide everything and find out, as for a hidden tab.
    void revalidate();
  };

  useEffect(() => {
    mounted.current = true;
    if (typeof BroadcastChannel !== 'undefined') {
      channel.current = new BroadcastChannel('kaipay-auth-transition');
      channel.current.onmessage = (event: MessageEvent<unknown>) => {
        const phase = (event.data as { phase?: unknown } | null)?.phase;
        if (phase === 'begin') {
          remoteTransition.current = true;
          clearIdentity('changedElsewhere');
          setInitializing(false);
          setTransitioning(true);
        } else if (phase === 'complete') {
          remoteTransition.current = false;
          setTransitioning(transition.current);
          void revalidate();
        }
      };
    }
    void revalidate(true);
    // While a demo sandbox is being replaced, a page of the old one may still ask for something.
    const unsubscribe = onUnauthorized(() => { if (!isDemo() || !transition.current) clearIdentity('expired'); });
    const focused = () => { if (currentUser.current) void recheck(); };
    const visible = () => { if (document.visibilityState === 'visible' && currentUser.current) void revalidate(); };
    window.addEventListener('focus', focused);
    document.addEventListener('visibilitychange', visible);
    return () => {
      mounted.current = false;
      lifetime.current++;
      resetSessionTransport();
      unsubscribe();
      window.removeEventListener('focus', focused);
      document.removeEventListener('visibilitychange', visible);
      channel.current?.close();
      channel.current = null;
    };
  }, []);

  const login = async (username: string, password: string) => {
    if (transition.current || remoteTransition.current) throw new Error('An authentication transition is already in progress.');
    transition.current = true; setTransitioning(true);
    notifyTransition('begin');
    clearIdentity();
    const requestLifetime = lifetime.current;
    try {
      await refreshCsrf();
      if (requestLifetime !== lifetime.current || !mounted.current) return;
      await apiRequest<void>('/v1/auth/login', { authRequest: true, method: 'POST',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
        body: new URLSearchParams({ username, password }).toString() });
      await refreshCsrf();
      if (requestLifetime !== lifetime.current || !mounted.current) return;
      const identity = await readUser();
      if (requestLifetime === lifetime.current && mounted.current) restoreIdentity(identity);
    } catch (error) {
      if (isUnavailable(error) && requestLifetime === lifetime.current && mounted.current) setNotice('unavailable');
      throw error;
    } finally {
      transition.current = false;
      if (mounted.current) setTransitioning(remoteTransition.current);
      notifyTransition('complete');
    }
  };
  const startDemo = async () => {
    if (transition.current || remoteTransition.current) throw new Error('An authentication transition is already in progress.');
    transition.current = true; setTransitioning(true);
    notifyTransition('begin');
    try {
      // The page may have been open for longer than its session lasts.
      await refreshCsrf();
      await apiRequest<void>('/v1/demo/start', { authRequest: true, method: 'POST' });
      // From here on the browser belongs to the new sandbox.
      clearIdentity();
      setInitializing(true);
      const requestLifetime = lifetime.current;
      try {
        await refreshCsrf();
        const identity = await readUser();
        if (requestLifetime === lifetime.current && mounted.current) restoreIdentity(identity);
      } catch (error) {
        if (requestLifetime === lifetime.current && mounted.current) setNotice(isUnavailable(error) ? 'unavailable' : 'unverified');
        throw error;
      } finally {
        if (requestLifetime === lifetime.current && mounted.current) setInitializing(false);
      }
    } finally {
      transition.current = false;
      if (mounted.current) setTransitioning(remoteTransition.current);
      notifyTransition('complete');
    }
  };
  const acceptInvitation = async (username: string, code: string, password: string) => {
    if (transition.current || remoteTransition.current) {
      throw new InvitationNotSentError('busy');
    }
    // A fresh token, as for signing in: the form may have waited while the code was copied.
    try { await refreshCsrf(); }
    catch (failure) {
      throw new InvitationNotSentError(failure instanceof StaleSessionError ? 'busy' : 'unreachable');
    }
    await apiRequest<void>('/v1/auth/accept-invitation', { authRequest: true, method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body: new URLSearchParams({ username, code, password }).toString() });
    if (mounted.current) setNotice('passwordSet');
  };
  const logout = async () => {
    if (transition.current || remoteTransition.current) return;
    transition.current = true; setTransitioning(true);
    notifyTransition('begin');
    // Fence every old request immediately, retaining CSRF only for logout POST.
    lifetime.current++;
    resetSessionTransport(false);
    currentUser.current = null;
    setUser(null);
    setSignOuts((value) => value + 1);
    setRevision((value) => value + 1);
    try {
      await apiRequest<void>('/v1/auth/logout', { authRequest: true, method: 'POST' });
      clearIdentity();
      await refreshCsrf();
    } catch {
      if (mounted.current) clearIdentity('logoutUnconfirmed');
    } finally {
      transition.current = false;
      if (mounted.current) setTransitioning(remoteTransition.current);
      notifyTransition('complete');
    }
  };
  return <AuthContext.Provider value={{ user, initializing, revision, checks, signOuts, notice, transitioning, login, logout, startDemo, refresh: () => revalidate(!currentUser.current), acceptInvitation }}>{children}</AuthContext.Provider>;
}
export function useAuth() {
  const context = useContext(AuthContext);
  if (!context) throw new Error('useAuth requires AuthProvider');
  return context;
}
