import { apiRequest } from './fetchClient';
import { CreatedKey, Integration, IntegrationKey } from '../models/integration';

const path = '/v1/merchant-integration';

/** Plain requests: the page keeps the credential out of the query library's caches. */
export const integrationApi = {
  get: (merchantId: string, signal?: AbortSignal) => apiRequest<Integration>(path, { merchantId, signal }),
  createKey: (merchantId: string) => apiRequest<CreatedKey>(`${path}/keys`, { method: 'POST', merchantId }),
  revokeKey: (merchantId: string, keyId: string) =>
    apiRequest<IntegrationKey>(`${path}/keys/${encodeURIComponent(keyId)}/revoke`, { method: 'POST', merchantId }),
};
