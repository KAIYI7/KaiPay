import { Account } from './onboarding';
import { AdminAddress, CallbackReason } from './callback';

export type ReturnUrlState = 'REQUESTED' | 'APPROVED' | 'REJECTED' | 'WITHDRAWN' | 'REPLACED' | 'REMOVED' | 'REVOKED';

export interface ReturnUrl {
  id: string;
  url: string;
  state: ReturnUrlState;
  requestedBy: Account;
  requestedAt: string;
  reasonCode: CallbackReason | null;
}

export interface ReturnUrlSettings {
  /** Whether this installation leads payers back at all. */
  enabled: boolean;
  allowedOrigins: string[];
  approved: ReturnUrl | null;
  /** False for an approved address that the operator no longer allows. Payers don't get it. */
  shown: boolean;
  open: ReturnUrl | null;
  /** An administrator's last rejection or revocation, until the merchant asks again or another address is approved. */
  refused: ReturnUrl | null;
}

export type AdminReturnUrl = AdminAddress<ReturnUrlState>;
