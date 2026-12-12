import { JournalSourceType } from './ledger';

export type PayoutStatus = 'PENDING' | 'PAID' | 'FAILED';

/** A simulated payout. amountCents is integer sen; completedAt is null while PENDING. */
export interface Payout {
  payoutId: string;
  merchantId: string;
  status: PayoutStatus;
  amountCents: number;
  currency: string;
  itemCount: number;
  cutoffExclusive: string;
  createdAt: string;
  completedAt?: string | null;
}

/** One statement line; amountCents is its signed effect on the merchant balance. */
export interface PayoutItem {
  journalId: string;
  sourceType: JournalSourceType;
  amountCents: number;
  currency: string;
  postedAt: string;
  paymentId?: string | null;
  refundId?: string | null;
  returnedPayoutId?: string | null;
}
