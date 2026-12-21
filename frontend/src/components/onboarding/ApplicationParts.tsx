import { ReactNode } from 'react';
import { ApiError } from '../../models/api';
import { ApplicationDetails, ApplicationStatus, BusinessType, RegistryCheck, ReviewReason } from '../../models/onboarding';
import { Badge } from '../common/Badge';
import { Button } from '../common/Button';

type Variant = 'default' | 'success' | 'warning' | 'danger' | 'info' | 'purple';

export const statuses: Record<ApplicationStatus, { label: string; variant: Variant }> = {
  SUBMITTED: { label: 'Submitted', variant: 'info' },
  IN_REVIEW: { label: 'In review', variant: 'info' },
  PENDING_APPROVAL: { label: 'Waiting for approval', variant: 'purple' },
  CHANGES_REQUESTED: { label: 'Changes requested', variant: 'warning' },
  APPROVED: { label: 'Approved', variant: 'success' },
  REJECTED: { label: 'Rejected', variant: 'danger' },
  WITHDRAWN: { label: 'Withdrawn', variant: 'default' },
};
export const businessTypes: Record<BusinessType, string> = {
  RETAIL: 'Retail',
  FOOD_AND_BEVERAGE: 'Food and beverage',
  PROFESSIONAL_SERVICES: 'Professional services',
  DIGITAL_GOODS: 'Digital goods',
  EDUCATION: 'Education',
  TRAVEL: 'Travel',
  OTHER: 'Other',
};
export const reasons: Record<ReviewReason, string> = {
  LEGAL_NAME_UNCLEAR: 'The legal name is unclear',
  REGISTRATION_NUMBER_INCORRECT: 'The registration number looks wrong',
  BUSINESS_DETAILS_UNCLEAR: 'The business details are unclear',
  REGISTRATION_NOT_VERIFIED: 'The registration could not be verified',
  BUSINESS_NOT_SUPPORTED: 'This kind of business is not supported',
  DUPLICATE_APPLICATION: 'This application is a duplicate',
  NAME_VARIATION_ACCEPTED: 'The name difference is acceptable',
  REGISTRATION_CONFIRMED_MANUALLY: 'The registration was confirmed by hand (simulated)',
};
const checks: Record<RegistryCheck, { label: string; variant: Variant }> = {
  MATCH: { label: 'Match', variant: 'success' },
  NAME_MISMATCH: { label: 'Name mismatch', variant: 'warning' },
  NOT_FOUND: { label: 'Not found', variant: 'warning' },
};

export function StatusBadge({ status }: { status: ApplicationStatus }) {
  return <Badge variant={statuses[status]?.variant}>{statuses[status]?.label ?? status}</Badge>;
}
export function CheckBadge({ check }: { check: RegistryCheck }) {
  return <Badge variant={checks[check]?.variant}>{checks[check]?.label ?? check}</Badge>;
}

export function Fact({ term, children }: { term: string; children: ReactNode }) {
  return <div className="min-w-0"><dt className="text-slate-400">{term}</dt><dd className="text-slate-200">{children}</dd></div>;
}
/** The website stays plain text: it is made up, and nothing should open it. */
export function DetailFacts({ details }: { details: ApplicationDetails }) {
  return <>
    <Fact term="Business type">{businessTypes[details.businessType] ?? details.businessType}</Fact>
    <Fact term="Registration number"><span className="font-mono">{details.registrationNumber}</span></Fact>
    <Fact term="Contact email">{details.contactEmail}</Fact>
    <Fact term="Website">{details.website || '—'}</Fact>
    <div className="sm:col-span-2"><Fact term="Description">{details.description}</Fact></div>
  </>;
}

export function Pager({ total, page, last, setPage, noun = ['application', 'applications'] }:
  { total: number; page: number; last: boolean; setPage: (page: number) => void; noun?: [string, string] }) {
  return <div className="flex flex-wrap items-center justify-between gap-3 mt-4 text-sm text-slate-400">
    <span>{total} {total === 1 ? noun[0] : noun[1]} · Page {page + 1}</span>
    <div className="flex gap-2"><Button size="sm" variant="outline" disabled={!page} onClick={() => setPage(page - 1)}>Previous</Button>
      <Button size="sm" variant="outline" disabled={last || page >= 100} onClick={() => setPage(page + 1)}>Next</Button></div></div>;
}

/** A failed reload keeps what was loaded before, so the result of the last action stays readable. */
export function Outdated({ retry }: { retry: string }) {
  return <p role="alert" className="text-rose-300">The latest status could not be loaded, so this may be out of date. {retry} to try again.</p>;
}

/** These answers mean that nothing was saved, and they say why. After any other failure the change may have been saved. */
export function actionError(error: unknown) {
  return error instanceof ApiError && [400, 403, 404, 409, 422].includes(error.status) ? error.message :
    'KaiPay could not confirm whether this was saved. Check the current status before you try again.';
}
