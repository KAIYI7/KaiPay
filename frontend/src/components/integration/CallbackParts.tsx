import { useLanguage } from '../../i18n/language';
import { CallbackState } from '../../models/callback';
import { Badge } from '../common/Badge';

const variants: Record<CallbackState, 'default' | 'success' | 'warning' | 'danger' | 'info' | 'purple'> = {
  REQUESTED: 'purple',
  APPROVED: 'info',
  ACTIVATED: 'success',
  REJECTED: 'danger',
  REVOKED: 'danger',
  WITHDRAWN: 'default',
  DISABLED: 'default',
  REPLACED: 'default',
};

export function CallbackBadge({ state }: { state: CallbackState }) {
  const { t } = useLanguage();
  return <Badge variant={variants[state]}>{t.callback.states[state] ?? state}</Badge>;
}
