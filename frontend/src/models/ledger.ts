export type AccountType = 'ASSET' | 'LIABILITY' | 'EQUITY' | 'REVENUE' | 'EXPENSE';

export type EntryType = 'DEBIT' | 'CREDIT';

export type JournalSourceType = 'PAYMENT_CAPTURE' | 'PAYMENT_REFUND' | 'SETTLEMENT';

export interface LedgerEntry {
  id: string;
  accountNumber: string;
  accountName: string;
  accountType: AccountType;
  entryType: EntryType;
  amountCents: number;
  currency: string;
}

export interface Journal {
  id: string;
  journalNumber: string;
  sourceType: JournalSourceType;
  sourceId: string;
  eventId?: string | null;
  description: string;
  postedAt: string;
  currency?: string | null;
  totalDebitCents?: number | null;
  totalCreditCents?: number | null;
  entries: LedgerEntry[];
}

export interface MerchantBalance {
  merchantId: string;
  /** Not yet paid out; negative when refunds exceed unpaid earnings. */
  availableBalanceCents: number;
  /** PENDING simulated payouts, already out of the balance. */
  inTransitCents: number;
  pendingSettlementCents: number;
  totalVolumeCents: number;
  totalFeesCents: number;
  totalRefundsCents: number;
  currency: string;
}
