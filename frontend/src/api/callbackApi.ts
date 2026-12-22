import { apiRequest } from './fetchClient';
import { PageResponse } from '../models/payment';
import { AdminCallback, Callback, CallbackReason, CallbackSettings, CallbackState, CreatedSecret, TestOutcome } from '../models/callback';

const path = '/v1/merchant-integration/callback';
const adminPath = '/v1/admin/callbacks';
const post = <T>(merchantId: string, action: string) => apiRequest<T>(`${path}/${action}`, { method: 'POST', merchantId });

/** Plain requests: the page keeps the signing secret out of the query library's caches. */
export const callbackApi = {
  get: (merchantId: string, signal?: AbortSignal) => apiRequest<CallbackSettings>(path, { merchantId, signal }),
  request: (merchantId: string, url: string) => apiRequest<Callback>(path, { method: 'POST', merchantId, body: JSON.stringify({ url }) }),
  createSecret: (merchantId: string) => post<CreatedSecret>(merchantId, 'secret'),
  activate: (merchantId: string) => post<TestOutcome>(merchantId, 'activate'),
  test: (merchantId: string) => post<TestOutcome>(merchantId, 'test'),
  rotate: (merchantId: string) => post<Callback>(merchantId, 'rotate'),
  withdraw: (merchantId: string) => post<Callback>(merchantId, 'withdraw'),
  disable: (merchantId: string) => post<Callback>(merchantId, 'disable'),

  adminList: (state: CallbackState | null, page: number, signal?: AbortSignal) =>
    apiRequest<PageResponse<AdminCallback>>(`${adminPath}?${state ? `state=${state}&` : ''}page=${page}&size=20`, { signal }),
  decide: (id: string, action: 'approve' | 'reject' | 'revoke', reasonCode?: CallbackReason) =>
    apiRequest<AdminCallback>(`${adminPath}/${encodeURIComponent(id)}/${action}`,
      { method: 'POST', ...(reasonCode && { body: JSON.stringify({ reasonCode }) }) }),
};
