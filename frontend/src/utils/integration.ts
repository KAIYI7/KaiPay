/** Payments SettleTable creates through the integration API carry this key prefix; they stay read only in the UI. */
export function isIntegrationPayment(idempotencyKey: string | null | undefined): boolean {
  return (idempotencyKey || '').startsWith('int1:');
}
