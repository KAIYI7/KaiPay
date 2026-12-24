import { Account } from './onboarding';

export type CallbackState = 'REQUESTED' | 'APPROVED' | 'REJECTED' | 'WITHDRAWN' | 'ACTIVATED' | 'DISABLED' | 'REVOKED' | 'REPLACED';
export type CallbackReason = 'WRONG_ADDRESS' | 'NOT_RECOGNIZED' | 'SECURITY_CONCERN';

export interface Callback {
  id: string;
  url: string;
  state: CallbackState;
  /** A new secret for an address that was approved before. */
  rotation: boolean;
  /** Null until a signing secret is made. */
  keyId: string | null;
  requestedBy: Account;
  requestedAt: string;
  reasonCode: CallbackReason | null;
}

export interface CallbackTest {
  eventId: string;
  keyId: string;
  startedAt: string;
  result: string;
  httpStatus: number | null;
  /** The server showed that it has the signing secret. */
  proven: boolean;
}

export interface CallbackSettings {
  /** Whether this installation sends callbacks at all. */
  enabled: boolean;
  operatorManaged: boolean;
  allowedOrigins: string[];
  active: Callback | null;
  latest: Callback | null;
  /** The approved address that can get a new secret without another approval, or null. */
  rotatableUrl: string | null;
  tests: CallbackTest[];
}

/** The only answer that carries the signing secret. It is kept in the page's own state, nowhere else. */
export interface CreatedSecret { keyId: string; secret: string }
export interface TestOutcome { test: CallbackTest; activated: boolean }

/** An address that a merchant asked for, as an administrator sees it. */
export interface AdminAddress<S extends string> {
  id: string;
  url: string;
  state: S;
  /** Only for callbacks: a new secret for an address that was approved before. */
  rotation?: boolean;
  requestedBy: Account;
  requestedAt: string;
  reasonCode: CallbackReason | null;
  merchantId: string;
  merchantName: string;
  /** Null when the operator command made the requester's account. */
  requesterInvitedBy: Account | null;
  decidedBy: Account | null;
  decidedAt: string | null;
  endedBy: Account | null;
  endedAt: string | null;
}

export type AdminCallback = AdminAddress<CallbackState>;
