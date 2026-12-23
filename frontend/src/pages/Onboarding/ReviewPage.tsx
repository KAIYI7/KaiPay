import { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useParams, useSearchParams } from 'react-router-dom';
import { onboardingApi } from '../../api/onboardingApi';
import { useAuth } from '../../context/AuthContext';
import { AdminApplication, ApplicationStatus, ReviewAction, ReviewReason } from '../../models/onboarding';
import { Button } from '../../components/common/Button';
import { Card } from '../../components/common/Card';
import { Select } from '../../components/common/Select';
import { actionError, CheckBadge, DetailFacts, Fact, Outdated, Pager, StatusBadge } from '../../components/onboarding/ApplicationParts';
import { en } from '../../i18n/en';
import { useLanguage } from '../../i18n/language';
import { formatDate } from '../../utils/formatters';

const scope = ['admin-applications'];
const statusCodes = Object.keys(en.application.statuses) as ApplicationStatus[];

/** The filter and page number are in the address, so they survive the session check of a tab that was hidden and the Back button. */
export function ReviewQueuePage() {
  const [search, setSearch] = useSearchParams();
  const status = statusCodes.find((code) => code === search.get('status')) ?? null;
  const page = /^\d{1,2}$|^100$/.test(search.get('page') ?? '') ? Number(search.get('page')) : 0;
  const show = (nextStatus: string | null, nextPage: number) =>
    setSearch({ ...(nextStatus && { status: nextStatus }), ...(nextPage > 0 && { page: String(nextPage) }) });
  const applications = useQuery({ queryKey: [...scope, 'list', status, page], staleTime: 0,
    queryFn: ({ signal }) => onboardingApi.adminList(status, page, signal) });
  return <div className="space-y-6">
    <div><h1 className="text-2xl font-semibold text-slate-100">Merchant applications</h1>
      <p className="text-sm text-slate-400 mt-2">One administrator reviews and recommends, and another approves. Approval creates a simulated merchant.</p></div>
    <Card title="Applications" action={<Button size="sm" variant="outline" disabled={applications.isFetching} onClick={() => void applications.refetch()}>Refresh</Button>}>
      <div className="sm:max-w-xs"><Select label="Status" value={status ?? ''} options={[{ value: '', label: 'All' }, ...statusCodes.map((code) => ({ value: code, label: en.application.statuses[code] }))]}
        onChange={(event) => show(event.target.value, 0)} /></div>
      {applications.isError ? <p role="alert" className="text-rose-300 mt-5">Applications could not be loaded.</p> : applications.isPending ?
        <p role="status" className="text-slate-400 mt-5">Loading applications…</p> : <>
          {!applications.data.content.length ? <p className="text-slate-400 mt-5">{page ? 'There is nothing on this page.' : status ? 'No applications have this status.' : 'No applications yet.'}</p> :
            <div className="data-scroll mt-5" tabIndex={0} role="region" aria-label="Applications table"><table className="w-full text-left text-sm">
              <thead className="text-slate-400"><tr><th className="py-2 pr-4">Business</th><th className="pr-4">Applicant</th><th className="pr-4">Status</th>
                <th className="pr-4">Registry check</th><th>Last change</th></tr></thead>
              <tbody>{applications.data.content.map((item) => <tr key={item.applicationId} className="border-t border-slate-700 text-slate-300">
                <td className="py-3 pr-4"><Link className="text-emerald-400 underline" to={`/admin/applications/${item.applicationId}`}>{item.legalName}</Link></td>
                <td className="py-3 pr-4">{item.applicant.username}</td>
                <td className="py-3 pr-4"><StatusBadge status={item.status} /></td>
                <td className="py-3 pr-4"><CheckBadge check={item.registryCheck} /></td>
                <td className="py-3 whitespace-nowrap">{formatDate(item.updatedAt)}</td>
              </tr>)}</tbody></table></div>}
          <Pager total={en.application.total(applications.data.totalElements)} page={page} last={applications.data.last} setPage={(next) => show(status, next)} />
        </>}
    </Card>
  </div>;
}

export function ReviewPage() {
  const { id = '' } = useParams();
  return <Review key={id} id={id} />;
}

function Review({ id }: { id: string }) {
  const language = useLanguage();
  const client = useQueryClient();
  const key = [...scope, 'detail', id];
  const detail = useQuery({ queryKey: key, queryFn: ({ signal }) => onboardingApi.adminDetail(id, signal), staleTime: 0 });
  const review = useMutation({
    mutationFn: ({ action, version, reasonCode }: Decision & { version: number }) => onboardingApi.review(id, action, version, reasonCode),
    onSuccess: (application) => client.setQueryData(key, application),
    // Also after a failure: somebody else may have changed the application, or the answer was lost after it was saved.
    onSettled: () => client.invalidateQueries({ queryKey: scope }),
  });
  const back = <Link className="text-sm text-emerald-400 underline" to="/admin/applications">All applications</Link>;
  if (!detail.data) return <div className="space-y-4">{back}{detail.isError ? <p role="alert" className="text-rose-300">The application could not be loaded.</p> :
    <p role="status" className="text-slate-400">Loading the application…</p>}</div>;
  const application = detail.data;
  const inviter = application.applicantInvitedBy;
  const sameAdministrator = !!inviter && inviter.userId === application.recommendedBy?.userId;
  return <div className="space-y-6">
    <div className="space-y-2">{back}
      <div className="flex flex-wrap items-center gap-3"><h1 className="text-2xl font-semibold text-slate-100">{application.details.legalName}</h1>
        <span role="status"><StatusBadge status={application.status} /></span></div></div>
    {review.isError && <p role="alert" className="text-rose-300">{actionError(review.error, language)}</p>}
    {detail.isError && <Outdated retry="reload" />}
    {sameAdministrator && <div role="note" className="rounded-lg border border-amber-500/30 bg-amber-950/30 p-4 text-sm text-slate-200">
      {inviter.username} invited the applicant and also recommended this application. They knew the setup code, so they could control
      the applicant&apos;s account.{application.status === 'PENDING_APPROVAL' && ' Check the details yourself before you approve.'}</div>}
    <Decide key={application.version} application={application} pending={review.isPending}
      decide={(decision) => review.mutate({ ...decision, version: application.version })} />
    <Card title="Details"><dl className="grid grid-cols-1 sm:grid-cols-2 gap-3 text-sm">
      <Fact term="Applicant">{application.applicant.username}</Fact>
      <Fact term="Invited by">{inviter ? inviter.username : 'Nobody: the operator command created this account'}</Fact>
      <Fact term="Simulated registry check"><CheckBadge check={application.registryCheck} /></Fact>
      <DetailFacts details={application.details} />
      {application.reasonCode && <Fact term="Reason for the current status">{en.application.reasons[application.reasonCode] ?? application.reasonCode}</Fact>}
      {application.recommendedBy && <Fact term="Recommended by">{application.recommendedBy.username}</Fact>}
      {application.merchantId && <Fact term="Merchant ID"><span className="font-mono break-all">{application.merchantId}</span></Fact>}
    </dl>
      {!!application.merchantsWithSameName.length && <div className="mt-4 rounded-lg border border-amber-500/30 bg-amber-950/30 p-4 text-sm text-slate-200">
        <p>Other merchants already have this name. That is allowed, but check that this is not a duplicate.</p>
        <ul className="mt-2 font-mono text-xs break-all">{application.merchantsWithSameName.map((merchant) => <li key={merchant}>{merchant}</li>)}</ul></div>}
    </Card>
    <Card title="History"><ol className="space-y-3 text-sm text-slate-300">{application.history.map((event, index) => <li key={index}>
      <span className="text-slate-100">{en.application.statuses[event.status] ?? event.status}</span> by {event.actor.username}
      {event.reasonCode && <>: {en.application.reasons[event.reasonCode] ?? event.reasonCode}</>}
      {event.registryCheck && <span className="ml-2"><CheckBadge check={event.registryCheck} /></span>}
      <span className="block text-xs text-slate-400">{formatDate(event.createdAt)}</span></li>)}</ol></Card>
  </div>;
}

interface Decision { action: ReviewAction; reasonCode?: ReviewReason }
const decisions: Record<ReviewAction, { label: string; from: ApplicationStatus[]; codes: ReviewReason[]; effect: string }> = {
  'start-review': { label: 'Start review', from: ['SUBMITTED'], codes: [], effect: '' },
  recommend: { label: 'Recommend approval', from: ['IN_REVIEW'], codes: [], effect: '' },
  approve: { label: 'Approve', from: ['PENDING_APPROVAL'], codes: ['NAME_VARIATION_ACCEPTED', 'REGISTRATION_CONFIRMED_MANUALLY'],
    effect: 'This creates an active merchant and gives the applicant access to it. It cannot be undone here.' },
  'request-changes': { label: 'Request changes', from: ['IN_REVIEW', 'PENDING_APPROVAL'],
    codes: ['LEGAL_NAME_UNCLEAR', 'REGISTRATION_NUMBER_INCORRECT', 'BUSINESS_DETAILS_UNCLEAR'],
    effect: 'The applicant sees this reason and can correct the details. The review then starts again.' },
  reject: { label: 'Reject', from: ['SUBMITTED', 'IN_REVIEW', 'PENDING_APPROVAL', 'CHANGES_REQUESTED'],
    codes: ['REGISTRATION_NOT_VERIFIED', 'BUSINESS_NOT_SUPPORTED', 'DUPLICATE_APPLICATION'],
    effect: 'The applicant sees this reason. A rejected application cannot be reopened.' },
};

/** Starting a review and recommending happen at once. The other decisions ask first. The server checks every rule again. */
function Decide({ application, pending, decide }: { application: AdminApplication; pending: boolean; decide: (decision: Decision) => void }) {
  const { user } = useAuth();
  const [asking, setAsking] = useState<ReviewAction | null>(null);
  const [reason, setReason] = useState<ReviewReason | ''>('');
  const { status, registryCheck, recommendedBy } = application;
  const available = (Object.keys(decisions) as ReviewAction[]).filter((action) => decisions[action].from.includes(status));
  if (!available.length) return null;
  const own = status === 'PENDING_APPROVAL' && recommendedBy?.userId === user?.id;
  // An approval needs a reason only when it overrides the registry check.
  const codes = !asking || (asking === 'approve' && registryCheck === 'MATCH') ? [] : decisions[asking].codes;
  return <Card title="Decision">
    {status === 'CHANGES_REQUESTED' && <p className="text-sm text-slate-300 mb-4">Waiting for the applicant to send corrected details.</p>}
    {own && <p className="text-sm text-slate-200 mb-4">You recommended this application, so another administrator must approve it.</p>}
    <div className="flex flex-wrap gap-3">{available.map((action) => <Button key={action} id={`decide-${action}`} size="sm"
      variant={action === 'reject' || action === 'request-changes' ? 'outline' : 'primary'} disabled={pending || (own && action === 'approve')}
      aria-expanded={decisions[action].effect ? asking === action : undefined}
      onClick={() => { if (decisions[action].effect) { setAsking(action); setReason(''); } else decide({ action }); }}>{decisions[action].label}</Button>)}</div>
    {asking && <div role="group" aria-label={`Confirm: ${decisions[asking].label}`} className="mt-4 space-y-4 border-t border-slate-700 pt-4 max-w-xl">
      <p className="text-sm text-slate-300">{decisions[asking].effect}</p>
      {!!codes.length && <Select label={asking === 'approve' ? 'Reason for approving without a registry match' : 'Reason'} id="review-reason" value={reason}
        onChange={(event) => setReason(event.target.value as ReviewReason | '')}
        options={[{ value: '', label: 'Choose a reason' }, ...codes.map((code) => ({ value: code, label: en.application.reasons[code] }))]} />}
      <div className="flex flex-wrap gap-3"><Button size="sm" variant={asking === 'reject' ? 'danger' : 'primary'} isLoading={pending} disabled={!!codes.length && !reason}
        onClick={() => decide({ action: asking, reasonCode: reason || undefined })}>Confirm: {decisions[asking].label}</Button>
        <Button size="sm" variant="ghost" disabled={pending} onClick={() => { setAsking(null); document.getElementById(`decide-${asking}`)?.focus(); }}>Cancel</Button></div>
    </div>}
  </Card>;
}
