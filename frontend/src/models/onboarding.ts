export type ApplicationStatus =
  | 'SUBMITTED'
  | 'IN_REVIEW'
  | 'PENDING_APPROVAL'
  | 'CHANGES_REQUESTED'
  | 'APPROVED'
  | 'REJECTED'
  | 'WITHDRAWN';

export type BusinessType =
  | 'RETAIL'
  | 'FOOD_AND_BEVERAGE'
  | 'PROFESSIONAL_SERVICES'
  | 'DIGITAL_GOODS'
  | 'EDUCATION'
  | 'TRAVEL'
  | 'OTHER';

/** Result of the simulated registry check. Only administrators receive it. */
export type RegistryCheck = 'MATCH' | 'NAME_MISMATCH' | 'NOT_FOUND';

export type ReviewReason =
  | 'LEGAL_NAME_UNCLEAR'
  | 'REGISTRATION_NUMBER_INCORRECT'
  | 'BUSINESS_DETAILS_UNCLEAR'
  | 'REGISTRATION_NOT_VERIFIED'
  | 'BUSINESS_NOT_SUPPORTED'
  | 'DUPLICATE_APPLICATION'
  | 'NAME_VARIATION_ACCEPTED'
  | 'REGISTRATION_CONFIRMED_MANUALLY';

export interface ApplicationDetails {
  legalName: string;
  businessType: BusinessType;
  registrationNumber: string;
  contactEmail: string;
  website?: string | null;
  description: string;
}

/** version is sent back with every action, so an action on an outdated view is refused. */
interface ApplicationCore {
  applicationId: string;
  status: ApplicationStatus;
  version: number;
  createdAt: string;
  updatedAt: string;
}

export interface ApplicantSummary extends ApplicationCore {
  legalName: string;
}

/** merchantId and customerId are set once the application is approved. */
export interface ApplicantApplication extends ApplicationCore {
  details: ApplicationDetails;
  reasonCode?: ReviewReason | null;
  merchantId?: string | null;
  customerId?: string | null;
  history: { status: ApplicationStatus; reasonCode?: ReviewReason | null; createdAt: string }[];
}

export interface Account {
  userId: string;
  username: string;
}

export interface AdminSummary extends ApplicationCore {
  legalName: string;
  applicant: Account;
  registryCheck: RegistryCheck;
}

export interface AdminApplication extends ApplicationCore {
  applicant: Account;
  /** Null when the operator command created the applicant's account. */
  applicantInvitedBy?: Account | null;
  details: ApplicationDetails;
  registryCheck: RegistryCheck;
  merchantsWithSameName: string[];
  reasonCode?: ReviewReason | null;
  recommendedBy?: Account | null;
  merchantId?: string | null;
  history: {
    status: ApplicationStatus;
    reasonCode?: ReviewReason | null;
    registryCheck?: RegistryCheck | null;
    actor: Account;
    createdAt: string;
  }[];
}

export type ReviewAction = 'start-review' | 'recommend' | 'request-changes' | 'reject' | 'approve';
