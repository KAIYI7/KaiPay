import React, { useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useSearchParams } from 'react-router-dom';
import { invitationApi } from '../../api/invitationApi';
import { ApiError } from '../../models/api';
import { CreatedInvitation, InvitationStatus } from '../../models/invitation';
import { Badge } from '../../components/common/Badge';
import { Button } from '../../components/common/Button';
import { Card } from '../../components/common/Card';
import { CopyButton } from '../../components/common/CopyButton';
import { Input } from '../../components/common/Input';
import { Pager } from '../../components/onboarding/ApplicationParts';
import { formatDate } from '../../utils/formatters';

const scope = ['admin-invitations'];
const statuses: Record<InvitationStatus, { label: string; variant: 'info' | 'success' | 'default' | 'warning' }> = {
  OPEN: { label: 'Open', variant: 'info' },
  ACCEPTED: { label: 'Accepted', variant: 'success' },
  CANCELLED: { label: 'Cancelled', variant: 'default' },
  EXPIRED: { label: 'Expired', variant: 'warning' },
};
const usernameRule = /^[a-z0-9._-]{3,50}$/;

/**
 * Both actions are plain requests rather than mutations, because the query library keeps a mutation's result for
 * minutes after the page is left. The setup code lives only in this page's state and is gone once the page is.
 */
export function InvitationsPage() {
  const client = useQueryClient();
  const [search, setSearch] = useSearchParams();
  const page = /^\d{1,2}$|^100$/.test(search.get('page') ?? '') ? Number(search.get('page')) : 0;
  const list = useQuery({ queryKey: [...scope, page], staleTime: 0, queryFn: ({ signal }) => invitationApi.list(page, signal) });
  const reload = () => void client.invalidateQueries({ queryKey: scope });
  const [created, setCreated] = useState<CreatedInvitation | null>(null);
  const [cancelling, setCancelling] = useState('');
  const [cancelError, setCancelError] = useState('');

  const cancel = async (id: string) => {
    setCancelling(id); setCancelError('');
    try { await invitationApi.cancel(id); }
    catch (failure) {
      setCancelError(failure instanceof ApiError && [404, 409].includes(failure.status) ? failure.message :
        'KaiPay could not confirm whether the invitation was cancelled. Check its status in the list.');
    } finally { setCancelling(''); reload(); }
  };

  return <div className="space-y-6">
    <div><h1 className="text-2xl font-semibold text-slate-100">Merchant users</h1>
      <p className="text-sm text-slate-400 mt-2 max-w-3xl">An invitation lets one person create a merchant user and choose its password.
        It cannot create an administrator or give access to an existing merchant. Its setup code works once, for 24 hours.</p>
      <p className="text-sm text-slate-400 mt-2 max-w-3xl">You see the code, so you could use it yourself. A merchant user can apply for a merchant,
        and a second administrator must approve that application. The review page shows who invited each applicant.</p></div>
    <Card title="Invite a merchant user">
      {created ? <CodePanel result={created} done={() => { setCreated(null); setTimeout(focusUsername); }} /> :
        <InviteForm created={setCreated} reload={reload} />}
    </Card>
    <Card title="Invitations" action={<Button size="sm" variant="outline" disabled={list.isFetching} onClick={() => void list.refetch()}>Refresh</Button>}>
      {cancelError && <p role="alert" className="text-rose-300 mb-4">{cancelError}</p>}
      {list.isError ? <p role="alert" className="text-rose-300">Invitations could not be loaded.</p> : list.isPending ?
        <p role="status" className="text-slate-400">Loading invitations…</p> : <>
          {!list.data.content.length ? <p className="text-slate-400">{page ? 'There is nothing on this page.' : 'No invitations yet.'}</p> :
            <div className="data-scroll" tabIndex={0} role="region" aria-label="Invitations table"><table className="w-full text-left text-sm">
              <thead className="text-slate-400"><tr><th className="py-2 pr-4">Username</th><th className="pr-4">Status</th><th className="pr-4">Invited by</th>
                <th className="pr-4">Created</th><th className="pr-4">Valid until</th><th className="pr-4">Closed</th><th><span className="sr-only">Action</span></th></tr></thead>
              <tbody>{list.data.content.map((item) => <tr key={item.invitationId} className="border-t border-slate-700 text-slate-300">
                <td className="py-3 pr-4 font-mono">{item.username}</td>
                <td className="py-3 pr-4"><Badge variant={statuses[item.status]?.variant}>{statuses[item.status]?.label ?? item.status}</Badge></td>
                <td className="py-3 pr-4">{item.invitedBy.username}</td>
                <td className="py-3 pr-4 whitespace-nowrap">{formatDate(item.createdAt)}</td>
                <td className="py-3 pr-4 whitespace-nowrap">{formatDate(item.expiresAt)}</td>
                <td className="py-3 pr-4 whitespace-nowrap">{item.closedAt ? formatDate(item.closedAt) : '—'}
                  {item.cancelledBy && <span className="block text-xs text-slate-400">by {item.cancelledBy.username}</span>}</td>
                <td className="py-3">{item.status === 'OPEN' && <Button size="sm" variant="outline" isLoading={cancelling === item.invitationId}
                  disabled={!!cancelling} aria-label={`Cancel the invitation for ${item.username}`} onClick={() => void cancel(item.invitationId)}>Cancel</Button>}</td>
              </tr>)}</tbody></table></div>}
          <Pager total={`${list.data.totalElements} ${list.data.totalElements === 1 ? 'invitation' : 'invitations'}`} page={page} last={list.data.last}
            setPage={(next) => setSearch(next > 0 ? { page: String(next) } : {})} />
        </>}
      <p className="text-sm text-slate-400 mt-4">Accounts made with the operator command are not listed here.</p>
    </Card>
  </div>;
}

const focusUsername = () => document.getElementById('invite-username')?.focus();

function InviteForm({ created, reload }: { created: (result: CreatedInvitation) => void; reload: () => void }) {
  const [username, setUsername] = useState('');
  const [error, setError] = useState('');
  const [pending, setPending] = useState(false);
  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    const value = username.trim();
    if (!usernameRule.test(value)) {
      setError('Use 3 to 50 characters: lowercase letters, digits, dots, hyphens and underscores.');
      focusUsername();
      return;
    }
    setPending(true); setError('');
    try { created(await invitationApi.invite(value)); }
    catch (failure) {
      setError(failure instanceof ApiError && [400, 409].includes(failure.status) ? failure.message :
        'KaiPay could not confirm whether the invitation was made. If it is listed as open, cancel it and invite again: its code was not shown.');
    } finally { setPending(false); reload(); }
  };
  return <form className="space-y-4 max-w-md" onSubmit={(event) => void submit(event)} noValidate>
    {error && <p role="alert" className="text-rose-300 text-sm">{error}</p>}
    <Input label="Username" id="invite-username" value={username} autoComplete="off" spellCheck={false} autoCapitalize="none"
      helperText="3 to 50 characters: lowercase letters, digits, dots, hyphens and underscores."
      onChange={(event) => setUsername(event.target.value)} />
    <Button type="submit" isLoading={pending}>Create invitation</Button>
  </form>;
}

function CodePanel({ result, done }: { result: CreatedInvitation; done: () => void }) {
  const [copy, setCopy] = useState<'copied' | 'failed' | null>(null);
  const heading = useRef<HTMLParagraphElement>(null);
  useEffect(() => { heading.current?.focus(); }, []);
  return <div className="rounded-lg border border-amber-500/40 bg-amber-950/30 p-4 space-y-3 text-sm text-slate-300 max-w-2xl">
    <p ref={heading} tabIndex={-1} className="font-semibold text-slate-100 focus:outline-none">Shown once. Copy it before you leave this window.</p>
    <p>Give this setup code to the person who will use <span className="font-mono text-slate-100">{result.invitation.username}</span>, and only to them.
      They enter both on the sign-in page, under “Set your password”, before {formatDate(result.invitation.expiresAt)}.</p>
    <div><p id="setup-code-label" className="text-xs text-slate-400">Setup code</p>
      <div className="flex items-center gap-2"><code aria-describedby="setup-code-label" className="font-mono text-lg text-slate-100 break-all select-all">{result.setupCode}</code>
        <CopyButton text={result.setupCode} label="Copy the setup code" onResult={(copied) => setCopy(copied ? 'copied' : 'failed')} /></div></div>
    <p role="status">{copy === 'copied' ? 'Copied.' : copy === 'failed' ? 'Copying failed. Select the code and copy it yourself.' : ''}</p>
    <p>If the code is lost, cancel this invitation and invite again.</p>
    <Button size="sm" variant="outline" onClick={done}>Done</Button>
  </div>;
}
