import { useLanguage } from '../../i18n/language';
import { ReturnUrlState } from '../../models/returnUrl';
import { Badge } from '../common/Badge';

const variants: Record<ReturnUrlState, 'default' | 'success' | 'danger' | 'purple'> = {
  REQUESTED: 'purple',
  APPROVED: 'success',
  REJECTED: 'danger',
  REVOKED: 'danger',
  WITHDRAWN: 'default',
  REMOVED: 'default',
  REPLACED: 'default',
};

export function ReturnUrlBadge({ state }: { state: ReturnUrlState }) {
  const { t } = useLanguage();
  return <Badge variant={variants[state]}>{t.returnUrl.states[state] ?? state}</Badge>;
}
