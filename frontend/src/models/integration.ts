import { Account } from './onboarding';

export interface IntegrationKey {
  keyId: string;
  createdBy: Account;
  createdAt: string;
  revokedAt: string | null;
  /** Null for a key that an operator revoked. */
  revokedBy: Account | null;
}

export interface Integration {
  /** Whether this installation accepts keys made here at all. */
  enabled: boolean;
  operatorManaged: boolean;
  merchantId: string;
  /** Null until the first key is made. */
  integrationId: string | null;
  keys: IntegrationKey[];
}

/** The only answer that carries the credential. It is kept in the page's own state, nowhere else. */
export interface CreatedKey {
  integrationId: string;
  key: IntegrationKey;
  credential: string;
}
