/** What KaiPay does next if the payment stays unfinished. Only the first two lead to another try. */
export type UnfinishedNext = 'IN_OUTBOX' | 'SEND_AGAIN' | 'NO_ANSWER' | 'TOO_OLD' | 'USED_UP' | 'SWITCHED_OFF' | 'UNCLEAR_RECORD' | 'NO_EVENT';

export interface UnfinishedPayment {
  paymentId: string;
  merchantId: string;
  status: 'CREATED' | 'PROCESSING';
  createdAt: string;
  answer: 'NONE' | 'UNRESOLVED' | 'APPROVED' | 'DECLINED' | 'REJECTED_NO_ACCEPTANCE';
  timesAsked: number;
  timesSentAgain: number;
  sentAgainAt: string | null;
  next: UnfinishedNext;
  nextAt: string | null;
}
