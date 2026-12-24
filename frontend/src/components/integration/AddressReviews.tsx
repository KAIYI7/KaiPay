import { Fragment, ReactNode, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useSearchParams } from 'react-router-dom';
import { useAuth } from '../../context/AuthContext';
import { AdminAddress, CallbackReason } from '../../models/callback';
import { PageResponse } from '../../models/payment';
import { Button } from '../common/Button';
import { Card } from '../common/Card';
import { Select } from '../common/Select';
import { actionError, Outdated, Pager } from '../onboarding/ApplicationParts';
import { en } from '../../i18n/en';
import { useLanguage } from '../../i18n/language';
import { formatDate } from '../../utils/formatters';

type AddressAction = 'approve' | 'reject' | 'revoke';

/** What differs between callbacks and return addresses. */
interface Review<S extends string> {
  title: string;
  intro: string;
  /** One of them and many, in lower case. */
  one: string;
  many: string;
  states: Record<S, string>;
  badge: (state: S) => ReactNode;
  /** What an administrator can do from which states, and what follows. */
  actions: Record<AddressAction, { from: S[]; effect: string }>;
  list: (state: S | null, page: number, signal: AbortSignal) => Promise<PageResponse<AdminAddress<S>>>;
  decide: (id: string, action: AddressAction, reason?: CallbackReason) => Promise<unknown>;
}
const labels: Record<AddressAction, string> = { approve: 'Approve', reject: 'Reject', revoke: 'Revoke' };
const reasonCodes = Object.keys(en.callback.reasons) as CallbackReason[];
const capital = (text: string) => text[0].toUpperCase() + text.slice(1);

/** Addresses that merchants asked for, and the decisions of an administrator about them. */
export function AddressReviews<S extends string>({ review }: { review: Review<S> }) {
  const { one, many, actions } = review;
  const states = Object.keys(review.states) as S[];
  const scope = `admin-${many}`;
  const language = useLanguage();
  const client = useQueryClient();
  const [search, setSearch] = useSearchParams();
  const state = states.find((code) => code === search.get('state')) ?? null;
  const page = /^\d{1,2}$|^100$/.test(search.get('page') ?? '') ? Number(search.get('page')) : 0;
  const show = (nextState: string | null, nextPage: number) =>
    setSearch({ ...(nextState && { state: nextState }), ...(nextPage > 0 && { page: String(nextPage) }) });
  const list = useQuery({ queryKey: [scope, state, page], staleTime: 0, queryFn: ({ signal }) => review.list(state, page, signal) });
  const [asking, setAsking] = useState<{ id: string; action: AddressAction } | null>(null);
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');

  const decide = async (id: string, action: AddressAction, reason?: CallbackReason) => {
    setBusy(id); setError('');
    try { await review.decide(id, action, reason); setAsking(null); }
    catch (failure) { setError(actionError(failure, language)); }
    finally { setBusy(''); void client.invalidateQueries({ queryKey: [scope] }); }
  };

  return <div className="space-y-6">
    <div><h1 className="text-2xl font-semibold text-slate-100">{review.title}</h1>
      <p className="text-sm text-slate-400 mt-2 max-w-3xl">{review.intro}</p></div>
    <Card title={capital(many)} action={<Button size="sm" variant="outline" disabled={list.isFetching} onClick={() => void list.refetch()}>Refresh</Button>}>
      <div className="sm:max-w-xs"><Select label="Status" value={state ?? ''} options={[{ value: '', label: 'All' },
        ...states.map((code) => ({ value: code, label: review.states[code] }))]} onChange={(event) => { setAsking(null); show(event.target.value, 0); }} /></div>
      {error && <p role="alert" className="text-rose-300 text-sm mt-5">{error}</p>}
      {!list.data ? list.isError ? <p role="alert" className="text-rose-300 mt-5">{capital(many)} could not be loaded.</p> :
        <p role="status" className="text-slate-400 mt-5">Loading {many}…</p> : <>
          {list.isError && <div className="mt-5"><Outdated /></div>}
          {!list.data.content.length ? <p className="text-slate-400 mt-5">{page ? 'There is nothing on this page.' : state ? `No ${many} have this status.` : `No ${many} yet.`}</p> :
            <div className="data-scroll mt-5" tabIndex={0} role="region" aria-label={`${capital(many)} table`}>
              {/* Narrower than other tables, so that no button is out of sight in a small window. */}
              <table className="w-full text-left text-sm" style={{ minWidth: '40rem' }}>
              <thead className="text-slate-400"><tr><th className="py-2 pr-4">Merchant</th><th className="pr-4">Address</th><th className="pr-4">Status</th>
                <th>Requested</th></tr></thead>
              <tbody>{list.data.content.map((item) => <Fragment key={item.id}>
                <Row review={review} item={item} busy={!!busy} asking={asking?.id === item.id ? asking.action : null} ask={(action) => { setError(''); setAsking({ id: item.id, action }); }} />
                {asking?.id === item.id && actions[asking.action].from.includes(item.state) && <tr><td colSpan={4} className="pb-4">
                  <Confirm key={asking.action} item={item} action={asking.action} effect={actions[asking.action].effect} pending={busy === item.id} cancel={() => setAsking(null)}
                    confirm={(reason) => void decide(item.id, asking.action, reason)} /></td></tr>}
              </Fragment>)}</tbody></table></div>}
          <Pager total={`${list.data.totalElements} ${list.data.totalElements === 1 ? one : many}`} page={page} last={list.data.last} setPage={(next) => { setAsking(null); show(state, next); }} />
        </>}
    </Card>
  </div>;
}

function Row<S extends string>({ review: { badge, actions }, item, busy, asking, ask }:
  { review: Review<S>; item: AdminAddress<S>; busy: boolean; asking: AddressAction | null; ask: (action: AddressAction) => void }) {
  const by = 'block text-xs text-slate-400';
  return <tr className="border-t border-slate-700 text-slate-300 align-top">
    <td className="py-3 pr-4">{item.merchantName}<span className={`${by} font-mono`}>{item.merchantId}</span></td>
    <td className="py-3 pr-4"><span className="font-mono break-all">{item.url}</span>{item.rotation && <span className={by}>New signing secret for an approved address</span>}</td>
    <td className="py-3 pr-4">{badge(item.state)}{item.reasonCode && <span className={by}>{en.callback.reasons[item.reasonCode] ?? item.reasonCode}</span>}
      {item.decidedBy && <span className={by}>decided by {item.decidedBy.username}, {formatDate(item.decidedAt ?? '')}</span>}
      {item.endedBy && <span className={by}>ended by {item.endedBy.username}, {formatDate(item.endedAt ?? '')}</span>}
      <div className="flex flex-wrap gap-2 mt-2 empty:hidden">{(Object.keys(actions) as AddressAction[]).filter((action) => actions[action].from.includes(item.state)).map((action) =>
      <Button key={action} size="sm" variant={action === 'approve' ? 'primary' : 'outline'} disabled={busy} aria-expanded={asking === action}
        aria-label={`${labels[action]} ${item.url} for ${item.merchantName}`} onClick={() => ask(action)}>{labels[action]}</Button>)}</div></td>
    <td className="py-3">{formatDate(item.requestedAt)}<span className={by}>by {item.requestedBy.username}</span>
      <span className={by}>{item.requesterInvitedBy ? `invited by ${item.requesterInvitedBy.username}` : 'account made by the operator'}</span></td>
  </tr>;
}

function Confirm({ item, action, effect, pending, confirm, cancel }:
  { item: AdminAddress<string>; action: AddressAction; effect: string; pending: boolean; confirm: (reason?: CallbackReason) => void; cancel: () => void }) {
  const { user } = useAuth();
  const [reason, setReason] = useState<CallbackReason | ''>('');
  const needsReason = action !== 'approve';
  return <div role="group" aria-label={`Confirm: ${labels[action]}`} className="rounded-lg border border-slate-700 p-4 space-y-4 max-w-2xl text-slate-300">
    <p>{effect}</p>
    {action === 'approve' && item.requesterInvitedBy && item.requesterInvitedBy.userId === user?.id &&
      <p className="text-amber-300">You invited {item.requestedBy.username} and saw the setup code, so you could control that account. It is better if another administrator decides.</p>}
    {needsReason && <Select label="Reason" id="review-reason" value={reason} options={[{ value: '', label: 'Choose a reason' },
      ...reasonCodes.map((code) => ({ value: code, label: en.callback.reasons[code] }))]} onChange={(event) => setReason(event.target.value as CallbackReason | '')} />}
    <div className="flex flex-wrap gap-2">
      <Button size="sm" variant={needsReason ? 'danger' : 'primary'} isLoading={pending} disabled={pending || (needsReason && !reason)}
        onClick={() => confirm(reason || undefined)}>{labels[action]} now</Button>
      <Button size="sm" variant="outline" disabled={pending} onClick={cancel}>Cancel</Button>
    </div></div>;
}
