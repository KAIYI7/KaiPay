import { Account } from './onboarding';

/** The list shows EXPIRED as soon as an open invitation's 24 hours are over. */
export type InvitationStatus = 'OPEN' | 'ACCEPTED' | 'CANCELLED' | 'EXPIRED';

export interface Invitation {
  invitationId: string;
  username: string;
  status: InvitationStatus;
  invitedBy: Account;
  createdAt: string;
  expiresAt: string;
  closedAt?: string | null;
  cancelledBy?: Account | null;
  userId?: string | null;
}

/** The only answer that carries the setup code. It is kept in the page's own state, nowhere else. */
export interface CreatedInvitation {
  invitation: Invitation;
  setupCode: string;
}
