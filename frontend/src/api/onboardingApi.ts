import { apiRequest } from './fetchClient';
import { PageResponse } from '../models/payment';
import {
  AdminApplication, AdminSummary, ApplicantApplication, ApplicantSummary, ApplicationDetails, ApplicationStatus,
  ReviewAction, ReviewReason,
} from '../models/onboarding';

const own = '/v1/onboarding/applications';
const all = '/v1/admin/onboarding/applications';

function post<T>(path: string, body: unknown) {
  return apiRequest<T>(path, { method: 'POST', body: JSON.stringify(body) });
}
/** The form only submits once both boxes are ticked. */
const confirmed = { detailsSynthetic: true, detailsComplete: true };

/** Applications belong to the user, not to a merchant, so these calls send no X-Merchant-Id. */
export const onboardingApi = {
  list: (page: number, signal?: AbortSignal) =>
    apiRequest<PageResponse<ApplicantSummary>>(`${own}?page=${page}&size=20`, { signal }),
  detail: (id: string, signal?: AbortSignal) =>
    apiRequest<ApplicantApplication>(`${own}/${encodeURIComponent(id)}`, { signal }),
  submit: (details: ApplicationDetails) => post<ApplicantApplication>(own, { details, ...confirmed }),
  resubmit: (id: string, version: number, details: ApplicationDetails) =>
    post<ApplicantApplication>(`${own}/${encodeURIComponent(id)}/resubmit`, { version, details, ...confirmed }),
  withdraw: (id: string, version: number) =>
    post<ApplicantApplication>(`${own}/${encodeURIComponent(id)}/withdraw`, { version }),

  adminList: (status: ApplicationStatus | null, page: number, signal?: AbortSignal) =>
    apiRequest<PageResponse<AdminSummary>>(`${all}?page=${page}&size=20${status ? `&status=${status}` : ''}`, { signal }),
  adminDetail: (id: string, signal?: AbortSignal) =>
    apiRequest<AdminApplication>(`${all}/${encodeURIComponent(id)}`, { signal }),
  review: (id: string, action: ReviewAction, version: number, reasonCode?: ReviewReason) =>
    post<AdminApplication>(`${all}/${encodeURIComponent(id)}/${action}`, { version, reasonCode }),
};
