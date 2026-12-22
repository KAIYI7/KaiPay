/** Payments created through the integration API carry this key prefix. The backend refuses to capture or refund them in the browser. */
export function isIntegrationPayment(idempotencyKey: string | null | undefined): boolean {
  return (idempotencyKey || '').startsWith('int1:');
}
