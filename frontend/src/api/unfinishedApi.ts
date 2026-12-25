import { apiRequest } from './fetchClient';
import { PageResponse } from '../models/payment';
import { UnfinishedPayment } from '../models/unfinished';

export const unfinishedApi = {
  list: (page: number, signal?: AbortSignal) => apiRequest<PageResponse<UnfinishedPayment>>(`/v1/events/unfinished?page=${page}&size=20`, { signal }),
};
