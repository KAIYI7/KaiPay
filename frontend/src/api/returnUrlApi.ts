import { apiRequest } from './fetchClient';
import { PageResponse } from '../models/payment';
import { CallbackReason } from '../models/callback';
import { AdminReturnUrl, ReturnUrl, ReturnUrlSettings, ReturnUrlState } from '../models/returnUrl';

const path = '/v1/merchant-integration/return-url';
const adminPath = '/v1/admin/return-urls';

export const returnUrlApi = {
  get: (merchantId: string, signal?: AbortSignal) => apiRequest<ReturnUrlSettings>(path, { merchantId, signal }),
  request: (merchantId: string, url: string) => apiRequest<ReturnUrl>(path, { method: 'POST', merchantId, body: JSON.stringify({ url }) }),
  withdraw: (merchantId: string, id: string) => apiRequest<ReturnUrl>(`${path}/${encodeURIComponent(id)}/withdraw`, { method: 'POST', merchantId }),
  remove: (merchantId: string, id: string) => apiRequest<ReturnUrl>(`${path}/${encodeURIComponent(id)}/remove`, { method: 'POST', merchantId }),

  adminList: (state: ReturnUrlState | null, page: number, signal?: AbortSignal) =>
    apiRequest<PageResponse<AdminReturnUrl>>(`${adminPath}?${state ? `state=${state}&` : ''}page=${page}&size=20`, { signal }),
  decide: (id: string, action: 'approve' | 'reject' | 'revoke', reasonCode?: CallbackReason) =>
    apiRequest<AdminReturnUrl>(`${adminPath}/${encodeURIComponent(id)}/${action}`,
      { method: 'POST', ...(reasonCode && { body: JSON.stringify({ reasonCode }) }) }),
};
