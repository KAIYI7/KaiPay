/** The payer's two requests. They carry the token of one link and nothing else: no session, cookie or merchant. */

export type CheckoutState = 'READY' | 'PROCESSING' | 'APPROVED' | 'DECLINED' | 'FAILED' | 'EXPIRED' | 'CLOSED' | 'AMOUNT_CHANGED' | 'UNCLEAR';

export interface CheckoutView {
  state: CheckoutState;
  merchantName: string;
  amountCents: number;
  currency: string;
  reference: string;
  expiresAt: string;
  secondsLeft: number;
  /** When the payment last changed, or null while there is none. */
  changedAt: string | null;
  /** The merchant's approved address, or null. It says nothing about the payment. */
  returnUrl: string | null;
}

/** An answer other than the status. code is null when no answer came, so nobody knows what the server did. */
export class CheckoutProblem extends Error {
  constructor(readonly code: string | null, readonly retryAfterSeconds: number | null = null) { super(code ?? 'No answer'); }
}

const TIMEOUT_MS = 15_000;

async function request(method: 'GET' | 'POST', path: string, token: string, signal: AbortSignal): Promise<CheckoutView> {
  const controller = new AbortController();
  const abort = () => controller.abort();
  signal.addEventListener('abort', abort, { once: true });
  if (signal.aborted) abort();
  const timer = setTimeout(abort, TIMEOUT_MS);
  try {
    const response = await fetch(path, {
      method, headers: { Authorization: `Bearer ${token}` }, credentials: 'omit', cache: 'no-store', signal: controller.signal,
    });
    const body = await response.json();
    if (response.ok && body?.data?.state) return body.data;
    throw new CheckoutProblem(typeof body?.code === 'string' ? body.code : null, Number(response.headers.get('Retry-After')) || null);
  } catch (failure) {
    throw failure instanceof CheckoutProblem ? failure : new CheckoutProblem(null);
  } finally {
    clearTimeout(timer);
    signal.removeEventListener('abort', abort);
  }
}

export const checkoutApi = {
  read: (token: string, signal: AbortSignal) => request('GET', '/v1/checkout', token, signal),
  pay: (token: string, signal: AbortSignal) => request('POST', '/v1/checkout/pay', token, signal),
};
