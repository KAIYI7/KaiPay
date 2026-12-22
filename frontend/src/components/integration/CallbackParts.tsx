import { CallbackReason, CallbackState } from '../../models/callback';
import { Badge } from '../common/Badge';

export const callbackStates: Record<CallbackState, { label: string; variant: 'default' | 'success' | 'warning' | 'danger' | 'info' | 'purple' }> = {
  REQUESTED: { label: 'Waiting for approval', variant: 'purple' },
  APPROVED: { label: 'Approved, not active', variant: 'info' },
  ACTIVATED: { label: 'Active', variant: 'success' },
  REJECTED: { label: 'Rejected', variant: 'danger' },
  REVOKED: { label: 'Revoked', variant: 'danger' },
  WITHDRAWN: { label: 'Withdrawn', variant: 'default' },
  DISABLED: { label: 'Disabled', variant: 'default' },
  REPLACED: { label: 'Replaced', variant: 'default' },
};
export const callbackReasons: Record<CallbackReason, string> = {
  WRONG_ADDRESS: 'The address looks wrong',
  NOT_RECOGNIZED: 'The merchant or the request is not recognized',
  SECURITY_CONCERN: 'There is a security concern',
};

export function CallbackBadge({ state }: { state: CallbackState }) {
  return <Badge variant={callbackStates[state]?.variant}>{callbackStates[state]?.label ?? state}</Badge>;
}
