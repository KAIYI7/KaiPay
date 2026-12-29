import { createContext, useContext } from 'react';

/** A refund as it was sent. */
export interface SentRefund {
  merchantId: string;
  paymentId: string;
  key: string;
  amountCents: number;
  reason?: string;
  /** It was sent before, and that answer is missing too. */
  again?: boolean;
}
interface SentRefunds {
  /** This user's refunds without an answer. Each may have been made. */
  refunds: SentRefund[];
  change: (update: (refunds: SentRefund[]) => SentRefund[]) => void;
}
/**
 * Lives outside of the pages. Leaving a page, or coming back to a hidden tab, would otherwise forget such a refund, and
 * the next one would get a new key and could refund twice.
 */
export const SentRefundsContext = createContext<SentRefunds | undefined>(undefined);
export function useSentRefunds() {
  const context = useContext(SentRefundsContext);
  if (!context) throw new Error('useSentRefunds must be used within a SentRefundsContext');
  return context;
}
