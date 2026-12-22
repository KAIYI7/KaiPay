import { useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { integrationApi } from '../../api/integrationApi';
import { ApiError } from '../../models/api';
import { CreatedKey, Integration, IntegrationKey } from '../../models/integration';
import { useMerchant } from '../../context/MerchantContext';
import { Badge } from '../../components/common/Badge';
import { Button } from '../../components/common/Button';
import { Card } from '../../components/common/Card';
import { CopyButton } from '../../components/common/CopyButton';
import { Outdated } from '../../components/onboarding/ApplicationParts';
import { formatDate } from '../../utils/formatters';

const maxActiveKeys = 2;
const refusal = (failure: unknown, otherwise: string) =>
  failure instanceof ApiError && failure.status >= 400 && failure.status < 500 ? failure.message : otherwise;

/**
 * Creating and revoking are plain requests rather than mutations, because the query library keeps a mutation's result
 * for minutes after the page is left. The credential lives only in this page's state and is gone once the page is.
 */
export function IntegrationPage() {
  const { activeMerchant } = useMerchant();
  const merchantId = activeMerchant.id;
  const client = useQueryClient();
  const scope = ['integration', merchantId];
  const settings = useQuery({ queryKey: scope, staleTime: 0, queryFn: ({ signal }) => integrationApi.get(merchantId, signal) });
  const [created, setCreated] = useState<CreatedKey | null>(null);
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');

  const run = async (name: string, action: () => Promise<unknown>, uncertain: string) => {
    setBusy(name); setError('');
    try { await action(); }
    catch (failure) { setError(refusal(failure, uncertain)); }
    finally { setBusy(''); void client.invalidateQueries({ queryKey: scope }); }
  };
  const create = () => run('create', async () => setCreated(await integrationApi.createKey(merchantId)),
    'KaiPay could not confirm whether the key was made. If a new key is listed, revoke it and create another: its credential was not shown.');
  const revoke = (keyId: string) => run(keyId, async () => {
    await integrationApi.revokeKey(merchantId, keyId);
    setCreated((shown) => shown?.key.keyId === keyId ? null : shown);
  }, 'KaiPay could not confirm whether the key was revoked. Check its status in the list.');

  return <div className="space-y-6">
    <div><h1 className="text-2xl font-semibold text-slate-100">Integration</h1>
      <p className="text-sm text-slate-400 mt-2 max-w-3xl">Connect your own server to {activeMerchant.name}. With an API key it can create simulated
        payments and read their status. It cannot capture, refund or see anything else, and no real money moves.</p></div>
    {!settings.data ? settings.isError ? <p role="alert" className="text-rose-300">Integration settings could not be loaded.</p> :
      <p role="status" className="text-slate-400">Loading integration settings…</p> : <>
        {/* A failed reload must not take away a credential or a message that is shown only once. */}
        {settings.isError && <Outdated retry="Choose Refresh" />}
        <Card title="API keys" action={<Button size="sm" variant="outline" disabled={settings.isFetching} onClick={() => void settings.refetch()}>Refresh</Button>}>
          {error && <p role="alert" className="text-rose-300 text-sm mb-4">{error}</p>}
          {created ? <CredentialPanel result={created} done={() => setCreated(null)} /> :
            <NewKey settings={settings.data} pending={busy === 'create'} disabled={!!busy} create={() => void create()} />}
          <KeyTable keys={settings.data.keys} busy={busy} revoke={(keyId) => void revoke(keyId)} />
          <p className="text-sm text-slate-400 mt-4 max-w-3xl">A key keeps working when the person who created it changes their password or leaves.
            Revoke every key you no longer need. Everyone who can sign in to this merchant can do that.</p>
        </Card>
        <Card title="Settings for your server">
          <dl className="space-y-3 text-sm">
            <Setting name="Merchant ID" value={settings.data.merchantId} />
            <Setting name="Integration ID" value={settings.data.integrationId} missing="Made together with the first key." />
            <div><dt className="text-slate-400">Credential</dt><dd className="text-slate-300">Shown once when you create a key.</dd></div>
            <div><dt className="text-slate-400">Base URL</dt><dd className="text-slate-300">The address of the KaiPay API, not of this page. In the local demo it is
              {' '}<code className="font-mono">http://127.0.0.1:28080</code>. Otherwise ask the operator.</dd></div>
          </dl>
          <p className="text-sm text-slate-400 mt-4 max-w-3xl">Payments that your server creates appear under Payments. They are read-only there.</p>
        </Card>
      </>}
  </div>;
}

function NewKey({ settings, pending, disabled, create }: { settings: Integration; pending: boolean; disabled: boolean; create: () => void }) {
  if (settings.operatorManaged) return <p className="text-sm text-slate-300">An operator manages this merchant's integration, so no keys can be made here.</p>;
  if (!settings.enabled) return <p className="text-sm text-amber-300">API keys are switched off in this KaiPay installation. Keys listed here don't work until
    the operator switches them on. You can still revoke them.</p>;
  const full = settings.keys.filter((key) => !key.revokedAt).length >= maxActiveKeys;
  return <div className="space-y-2">
    <Button onClick={create} isLoading={pending} disabled={disabled || full}>Create API key</Button>
    <p className="text-sm text-slate-400">{full ? 'Two keys are active. Revoke one to create another.' :
      'Up to two keys can be active, so you can try a new one before you revoke the old one.'}</p>
  </div>;
}

function KeyTable({ keys, busy, revoke }: { keys: IntegrationKey[]; busy: string; revoke: (keyId: string) => void }) {
  const [asking, setAsking] = useState('');
  if (!keys.length) return <p className="text-slate-400 mt-5">No keys yet.</p>;
  return <div className="data-scroll mt-5" tabIndex={0} role="region" aria-label="API keys table"><table className="w-full text-left text-sm">
    <thead className="text-slate-400"><tr><th className="py-2 pr-4">Key ID</th><th className="pr-4">Status</th><th className="pr-4">Created</th>
      <th className="pr-4">Revoked</th><th><span className="sr-only">Action</span></th></tr></thead>
    <tbody>{keys.map((key) => <tr key={key.keyId} className="border-t border-slate-700 text-slate-300">
      <td className="py-3 pr-4 font-mono">{key.keyId}</td>
      <td className="py-3 pr-4"><Badge variant={key.revokedAt ? 'default' : 'success'}>{key.revokedAt ? 'Revoked' : 'Active'}</Badge></td>
      <td className="py-3 pr-4 whitespace-nowrap">{formatDate(key.createdAt)}<span className="block text-xs text-slate-400">by {key.createdBy.username}</span></td>
      <td className="py-3 pr-4 whitespace-nowrap">{key.revokedAt ? <>{formatDate(key.revokedAt)}
        <span className="block text-xs text-slate-400">by {key.revokedBy?.username ?? 'an operator'}</span></> : '—'}</td>
      <td className="py-3">{!key.revokedAt && (asking === key.keyId ? <div className="flex flex-wrap items-center gap-2">
        <span>Its server stops working at once.</span>
        <Button size="sm" variant="danger" isLoading={busy === key.keyId} disabled={!!busy} aria-label={`Revoke ${key.keyId} now`}
          onClick={() => { setAsking(''); revoke(key.keyId); }}>Revoke now</Button>
        <Button size="sm" variant="outline" onClick={() => setAsking('')}>Keep</Button>
      </div> : <Button size="sm" variant="outline" isLoading={busy === key.keyId} disabled={!!busy} aria-label={`Revoke ${key.keyId}`}
        onClick={() => setAsking(key.keyId)}>Revoke</Button>)}</td>
    </tr>)}</tbody></table></div>;
}

function Setting({ name, value, missing }: { name: string; value: string | null; missing?: string }) {
  return <div><dt className="text-slate-400">{name}</dt>
    <dd className="text-slate-300">{value ? <span className="flex items-center gap-2"><code className="font-mono break-all">{value}</code>
      <CopyButton text={value} label={`Copy the ${name.toLowerCase()}`} /></span> : missing}</dd></div>;
}

function CredentialPanel({ result, done }: { result: CreatedKey; done: () => void }) {
  const [copy, setCopy] = useState<'copied' | 'failed' | null>(null);
  const heading = useRef<HTMLParagraphElement>(null);
  useEffect(() => { heading.current?.focus(); }, []);
  return <div className="rounded-lg border border-amber-500/40 bg-amber-950/30 p-4 space-y-3 text-sm text-slate-300 max-w-3xl">
    <p ref={heading} tabIndex={-1} className="font-semibold text-slate-100 focus:outline-none">Shown once. Copy it before you leave this window.</p>
    <p>Store this credential in your server's private settings. Whoever has it can create payments for this merchant.</p>
    <div><p id="credential-label" className="text-xs text-slate-400">Credential</p>
      <div className="flex items-center gap-2"><code aria-describedby="credential-label" className="font-mono text-slate-100 break-all select-all">{result.credential}</code>
        <CopyButton text={result.credential} label="Copy the credential" onResult={(copied) => setCopy(copied ? 'copied' : 'failed')} /></div></div>
    <p role="status">{copy === 'copied' ? 'Copied.' : copy === 'failed' ? 'Copying failed. Select the credential and copy it yourself.' : ''}</p>
    <p>If it is lost, revoke this key and create another.</p>
    <Button size="sm" variant="outline" onClick={done}>Done</Button>
  </div>;
}
