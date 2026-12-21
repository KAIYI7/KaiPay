import { apiRequest } from './fetchClient';
import { PageResponse } from '../models/payment';
import { CreatedInvitation, Invitation } from '../models/invitation';

const path = '/v1/admin/invitations';

/** Plain requests: the page keeps the setup code out of the query library's caches. */
export const invitationApi = {
  list: (page: number, signal?: AbortSignal) => apiRequest<PageResponse<Invitation>>(`${path}?page=${page}&size=20`, { signal }),
  invite: (username: string) => apiRequest<CreatedInvitation>(path, { method: 'POST', body: JSON.stringify({ username }) }),
  cancel: (id: string) => apiRequest<Invitation>(`${path}/${encodeURIComponent(id)}/cancel`, { method: 'POST' }),
};
