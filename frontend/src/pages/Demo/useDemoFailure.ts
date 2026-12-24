import { useLanguage } from '../../i18n/language';
import { ApiError } from '../../models/api';

/** Why there is no new sandbox, and when trying again may help. */
export function useDemoFailure() {
  const { t } = useLanguage();
  return (failure: unknown) => {
    const { code, retryAfterSeconds = 60 } = failure instanceof ApiError ? failure : {};
    const minutes = Math.ceil(retryAfterSeconds / 60);
    return code === 'DEMO_FULL' ? t.demo.full(minutes) : code === 'DEMO_VISITOR_LIMIT' ? t.demo.tooMany(minutes) : t.demo.failed;
  };
}
