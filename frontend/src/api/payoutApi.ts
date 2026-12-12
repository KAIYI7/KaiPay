import { apiRequest } from './fetchClient';
import { PageResponse } from '../models/payment';
import { Payout, PayoutItem } from '../models/payout';

function read<T>(merchantId: string, admin: boolean, suffix: string, signal?: AbortSignal, page?: { page: number; size: number }) {
  const params = new URLSearchParams();
  if (page) { params.set('page', String(page.page)); params.set('size', String(page.size)); }
  if (admin) params.set('merchantId', merchantId);
  const query = params.toString();
  return apiRequest<T>(`/v1/${admin ? 'admin/' : ''}payouts${suffix}${query ? `?${query}` : ''}`,
    { merchantId: admin ? undefined : merchantId, signal });
}
/** Read-only: payouts are created and settled by the operator command, never from the browser. */
export const payoutApi = {
  list: (merchantId: string, admin: boolean, page: number, signal?: AbortSignal) =>
    read<PageResponse<Payout>>(merchantId, admin, '', signal, { page, size: 20 }),
  detail: (merchantId: string, admin: boolean, payoutId: string, signal?: AbortSignal) =>
    read<Payout>(merchantId, admin, `/${encodeURIComponent(payoutId)}`, signal),
  items: (merchantId: string, admin: boolean, payoutId: string, page: number, signal?: AbortSignal) =>
    read<PageResponse<PayoutItem>>(merchantId, admin, `/${encodeURIComponent(payoutId)}/items`, signal, { page, size: 100 }),
};
