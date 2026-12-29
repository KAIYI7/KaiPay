import { ReactNode } from 'react';
import { TextLookup, useLanguage } from '../../i18n/language';
import { ApiError } from '../../models/api';
import { ApplicationDetails, ApplicationStatus, RegistryCheck } from '../../models/onboarding';
import { Badge } from '../common/Badge';
import { Button } from '../common/Button';

type Variant = 'default' | 'success' | 'warning' | 'danger' | 'info' | 'purple';

const variants: Record<ApplicationStatus, Variant> = {
  SUBMITTED: 'info',
  IN_REVIEW: 'info',
  PENDING_APPROVAL: 'purple',
  CHANGES_REQUESTED: 'warning',
  APPROVED: 'success',
  REJECTED: 'danger',
  WITHDRAWN: 'default',
};
const checks: Record<RegistryCheck, { label: string; variant: Variant }> = {
  MATCH: { label: 'Match', variant: 'success' },
  NAME_MISMATCH: { label: 'Name mismatch', variant: 'warning' },
  NOT_FOUND: { label: 'Not found', variant: 'warning' },
};

export function StatusBadge({ status }: { status: ApplicationStatus }) {
  const { t } = useLanguage();
  return <Badge variant={variants[status]}>{t.application.statuses[status] ?? status}</Badge>;
}
/** For administrators only, so it stays in English. */
export function CheckBadge({ check }: { check: RegistryCheck }) {
  return <Badge variant={checks[check]?.variant}>{checks[check]?.label ?? check}</Badge>;
}

export function Fact({ term, children, className = '' }: { term: string; children: ReactNode; className?: string }) {
  return <div className={`min-w-0 ${className}`}><dt className="text-slate-400">{term}</dt><dd className="text-slate-200">{children}</dd></div>;
}
/** The website stays plain text: it is made up, and nothing should open it. */
export function DetailFacts({ details }: { details: ApplicationDetails }) {
  const { t } = useLanguage();
  return <>
    <Fact term={t.application.facts.businessType}>{t.application.businessTypes[details.businessType] ?? details.businessType}</Fact>
    <Fact term={t.application.facts.registrationNumber}><span className="font-mono">{details.registrationNumber}</span></Fact>
    <Fact term={t.application.facts.contactEmail}>{details.contactEmail}</Fact>
    <Fact term={t.application.facts.website}>{details.website || '—'}</Fact>
    <Fact term={t.application.facts.description} className="sm:col-span-2">{details.description}</Fact>
  </>;
}

/** @param total how many there are, in words */
export function Pager({ total, page, last, setPage }: { total: string; page: number; last: boolean; setPage: (page: number) => void }) {
  const { t } = useLanguage();
  return <div className="flex flex-wrap items-center justify-between gap-3 mt-4 text-sm text-slate-400">
    <span>{total} · {t.common.page(page + 1)}</span>
    <div className="flex gap-2"><Button size="sm" variant="outline" disabled={!page} onClick={() => setPage(page - 1)}>{t.common.previous}</Button>
      <Button size="sm" variant="outline" disabled={last || page >= 100} onClick={() => setPage(page + 1)}>{t.common.next}</Button></div></div>;
}

/** A failed reload keeps what was loaded before, so the result of the last action stays readable. */
export function Outdated({ retry = 'refresh' }: { retry?: 'refresh' | 'reload' }) {
  const { t } = useLanguage();
  return <p role="alert" className="text-rose-300">{t.common.outdated[retry]}</p>;
}

/** These answers mean that nothing was saved, and they say why. After any other failure the change may have been saved. */
export function actionError(error: unknown, { t, errorText }: TextLookup) {
  return error instanceof ApiError && [400, 403, 404, 409, 422].includes(error.status) ? errorText(error) : t.common.checkBeforeRetry;
}
