import { TextLookup } from '../../i18n/language';
import { ApiError } from '../../models/api';

/** A 4xx answer says why nothing was done. After any other failure the change may have been made. */
export const refusal = (failure: unknown, otherwise: string, errorText: TextLookup['errorText']) =>
  failure instanceof ApiError && failure.status >= 400 && failure.status < 500 ? errorText(failure) : otherwise;
