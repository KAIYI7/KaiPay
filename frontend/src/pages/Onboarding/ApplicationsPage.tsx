import { useEffect, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from 'react-router-dom';
import { onboardingApi } from '../../api/onboardingApi';
import { useAuth } from '../../context/AuthContext';
import { useMerchant } from '../../context/MerchantContext';
import { ApplicantApplication, ApplicantSummary, ApplicationDetails, ApplicationStatus } from '../../models/onboarding';
import { PageResponse } from '../../models/payment';
import { Button } from '../../components/common/Button';
import { Card } from '../../components/common/Card';
import { CopyButton } from '../../components/common/CopyButton';
import { actionError, DetailFacts, Fact, Outdated, Pager, reasons, StatusBadge, statuses } from '../../components/onboarding/ApplicationParts';
import { formatDate } from '../../utils/formatters';
import { ApplicationForm, clearDraft, hasDraft } from './ApplicationForm';

const final: ApplicationStatus[] = ['APPROVED', 'REJECTED', 'WITHDRAWN'];
const meanings: Record<ApplicationStatus, string> = {
  SUBMITTED: 'Waiting for an administrator to start the review. You can still withdraw.',
  IN_REVIEW: 'An administrator is checking the details.',
  PENDING_APPROVAL: 'The review is done. A second administrator has to approve it.',
  CHANGES_REQUESTED: 'An administrator asked for changes. Correct the details below and send them again, or withdraw.',
  APPROVED: 'Your simulated merchant has been created.',
  REJECTED: 'This application is closed. You can start a new one.',
  WITHDRAWN: 'You withdrew this application. You can start a new one.',
};
const scope = ['applications'];

/** A merchant user's own applications. The newest is the only one that can still be open. */
export function ApplicationsPage() {
  const { user } = useAuth();
  const { availableMerchants } = useMerchant();
  const client = useQueryClient();
  const newDraft = `${user?.id}:new`;
  const [page, setPage] = useState(0);
  const [selected, setSelected] = useState<string | null>(null);
  const [applying, setApplying] = useState(() => hasDraft(newDraft));
  const list = (number: number) => ({ queryKey: [...scope, 'list', number], staleTime: 0,
    queryFn: ({ signal }: { signal: AbortSignal }) => onboardingApi.list(number, signal) });
  const newest = useQuery(list(0));
  const shown = useQuery(list(page));
  const submit = useMutation({ mutationFn: (details: ApplicationDetails) => onboardingApi.submit(details),
    onSuccess: (application) => {
      client.setQueryData([...scope, 'detail', application.applicationId], application);
      // Listed at once, so the form closes even if the list can't be reloaded.
      client.setQueryData<PageResponse<ApplicantSummary>>(list(0).queryKey, (first) => !first || first.content.some((item) => item.applicationId === application.applicationId) ? first :
        { ...first, totalElements: first.totalElements + 1, content: [{ ...application, legalName: application.details.legalName }, ...first.content] });
      setPage(0);
    },
    // Also after a failure: the application may exist, sent from another tab or by a request whose answer was lost.
    onSettled: () => client.invalidateQueries({ queryKey: [...scope, 'list'] }) });

  const latest = newest.data?.content[0];
  const open = !!latest && !final.includes(latest.status);
  const current = selected ?? latest?.applicationId;
  // An open application means that the form was saved, even if its answer was lost: show it, and don't bring the form back later.
  useEffect(() => {
    if (!open) return;
    setApplying(false); setSelected(null);
    if (hasDraft(newDraft)) clearDraft();
  }, [open, newDraft]);
  return <div className="space-y-6">
    <div className="flex flex-wrap justify-between items-center gap-4">
      <div><h1 className="text-2xl font-semibold text-slate-100">Merchant applications</h1>
        <p className="text-sm text-slate-400 mt-2">Apply for a simulated merchant. Use made-up details only: no real business is checked.</p></div>
      <Button variant="outline" disabled={newest.isFetching || submit.isPending} onClick={() => { submit.reset(); void client.invalidateQueries({ queryKey: scope }); }}>Refresh</Button>
    </div>
    {!availableMerchants.length && <p role="status" className="text-sm text-slate-300">This account has no active merchant yet.
      Payments and reports appear once an application is approved. If you had a merchant before, contact the demo operator.</p>}
    {submit.isError && <p role="alert" className="text-rose-300">{actionError(submit.error)}</p>}
    {!newest.data ? newest.isError ? <p role="alert" className="text-rose-300">Your applications could not be loaded.</p> :
      <p role="status" className="text-slate-400">Loading your applications…</p> : <>
        {newest.isError && !current && <Outdated retry="Choose Refresh" />}
        {current && <Application key={current} id={current} listFailed={newest.isError} onAction={submit.reset} />}
        {!open && <Card title={availableMerchants.length ? 'Apply for another business' : 'Apply for a merchant'}>
          {applying || !latest ?
            <ApplicationForm draftKey={newDraft} submitLabel="Submit application" pending={submit.isPending} onSubmit={submit.mutate} /> :
            <Button onClick={() => setApplying(true)}>Start a new application</Button>}
        </Card>}
        {newest.data.totalElements > 1 && <Card title="All your applications">
          {shown.isError ? <p role="alert" className="text-rose-300">This page could not be loaded.</p> : shown.isPending ?
            <p role="status" className="text-slate-400">Loading applications…</p> : <>
              <div className="data-scroll" tabIndex={0} role="region" aria-label="Applications table"><table className="w-full text-left text-sm">
                <thead className="text-slate-400"><tr><th className="py-2 pr-4">Business</th><th className="pr-4">Status</th><th className="pr-4">Submitted</th>
                  <th>Last change</th></tr></thead>
                <tbody>{shown.data.content.map((item) => <tr key={item.applicationId} className="border-t border-slate-700 text-slate-300">
                  <td className="py-3 pr-4"><button type="button" className="text-left text-emerald-400 underline" onClick={() => setSelected(item.applicationId)}>{item.legalName}</button></td>
                  <td className="py-3 pr-4"><StatusBadge status={item.status} /></td>
                  <td className="py-3 pr-4 whitespace-nowrap">{formatDate(item.createdAt)}</td>
                  <td className="py-3 whitespace-nowrap">{formatDate(item.updatedAt)}</td>
                </tr>)}</tbody></table></div>
              <Pager total={shown.data.totalElements} page={page} last={shown.data.last} setPage={setPage} />
            </>}
        </Card>}
      </>}
  </div>;
}

function Application({ id, listFailed, onAction }: { id: string; listFailed: boolean; onAction: () => void }) {
  const { user } = useAuth();
  const client = useQueryClient();
  const [withdrawing, setWithdrawing] = useState(false);
  const key = [...scope, 'detail', id];
  const detail = useQuery({ queryKey: key, queryFn: ({ signal }) => onboardingApi.detail(id, signal), staleTime: 0 });
  const change = useMutation({
    mutationFn: ({ version, details }: { version: number; details?: ApplicationDetails }) =>
      details ? onboardingApi.resubmit(id, version, details) : onboardingApi.withdraw(id, version),
    onMutate: onAction,
    onSuccess: (application) => { clearDraft(); client.setQueryData(key, application); },
    onSettled: () => { setWithdrawing(false); return client.invalidateQueries({ queryKey: scope }); },
  });
  if (!detail.data) return detail.isError ? <p role="alert" className="text-rose-300">The application could not be loaded.</p> :
    <p role="status" className="text-slate-400">Loading the application…</p>;
  const application = detail.data;
  const { status, version } = application;
  return <Card title={application.details.legalName} action={<StatusBadge status={status} />}>
    <p role="status" className="text-sm text-slate-300">{meanings[status]}</p>
    {application.reasonCode && <p className="text-sm text-slate-100 mt-2">Reason: {reasons[application.reasonCode] ?? application.reasonCode}.</p>}
    {change.isError && <p role="alert" className="text-rose-300 mt-3">{actionError(change.error)}</p>}
    {(detail.isError || listFailed) && <Outdated retry="Choose Refresh" />}
    {status === 'APPROVED' && <ApprovedMerchant application={application} />}
    {status === 'CHANGES_REQUESTED' ? <div className="mt-5">
      <ApplicationForm key={version} draftKey={`${user?.id}:${id}:${version}`} initial={application.details} submitLabel="Send again"
        pending={change.isPending} onSubmit={(details) => change.mutate({ version, details })} /></div> :
      <dl className="grid grid-cols-1 sm:grid-cols-2 gap-3 mt-5 text-sm"><DetailFacts details={application.details} /></dl>}
    <h3 className="text-sm font-semibold text-slate-100 mt-6">History</h3>
    <ol className="mt-2 space-y-2 text-sm text-slate-300">{application.history.map((event, index) => <li key={index}>
      {statuses[event.status]?.label ?? event.status}{event.reasonCode && <>: {reasons[event.reasonCode] ?? event.reasonCode}</>}
      <span className="block text-xs text-slate-400">{formatDate(event.createdAt)}</span></li>)}</ol>
    {(status === 'SUBMITTED' || status === 'CHANGES_REQUESTED') && <div className="mt-6 border-t border-slate-700 pt-4">
      <Button id="withdraw-application" size="sm" variant="outline" disabled={change.isPending} aria-expanded={withdrawing}
        onClick={() => setWithdrawing(true)}>Withdraw application</Button>
      {withdrawing && <div className="flex flex-wrap items-center gap-3 mt-4"><p className="text-sm text-slate-300">Withdraw this application? You can't reopen it.</p>
        <Button size="sm" variant="danger" isLoading={change.isPending} onClick={() => change.mutate({ version })}>Yes, withdraw</Button>
        <Button size="sm" variant="ghost" disabled={change.isPending}
          onClick={() => { setWithdrawing(false); document.getElementById('withdraw-application')?.focus(); }}>Keep it</Button></div>}
    </div>}
  </Card>;
}

function ApprovedMerchant({ application }: { application: ApplicantApplication }) {
  const { refresh } = useAuth();
  const { availableMerchants, setActiveMerchant } = useMerchant();
  const navigate = useNavigate();
  // The session view lists active memberships as of the last check, so a new merchant is missing until the next one.
  const merchant = availableMerchants.find((item) => item.id === application.merchantId);
  return <div className="mt-4 rounded-lg border border-emerald-500/30 bg-emerald-950/30 p-4 text-sm">
    <dl className="grid grid-cols-1 sm:grid-cols-2 gap-3">
      {([['Merchant ID', application.merchantId], ['Customer ID', application.customerId]] as const).map(([term, value]) =>
        <Fact key={term} term={term}>{value ? <span className="inline-flex items-center gap-1 font-mono break-all">{value}<CopyButton text={value} label={`Copy ${term}`} /></span> : '—'}</Fact>)}
    </dl>
    {merchant ? <><p className="text-slate-300 mt-3">A first payment needs this customer ID: copy it, then paste it into the Checkout simulator.</p>
      <Button size="sm" className="mt-3" onClick={() => { setActiveMerchant(merchant); navigate('/checkout-simulator'); }}>Open the Checkout simulator</Button></> :
      <><p className="text-slate-300 mt-3">This merchant is not in your merchant list. Load it to start using it. If it stays missing, the operator has suspended or closed it.</p>
        <Button size="sm" className="mt-3" onClick={() => void refresh()}>Load the merchant</Button></>}
  </div>;
}
