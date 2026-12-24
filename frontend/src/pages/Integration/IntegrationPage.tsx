import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { integrationApi } from '../../api/integrationApi';
import { CreatedKey, Integration, IntegrationKey } from '../../models/integration';
import { useMerchant } from '../../context/MerchantContext';
import { Badge } from '../../components/common/Badge';
import { Button } from '../../components/common/Button';
import { Card } from '../../components/common/Card';
import { CopyButton } from '../../components/common/CopyButton';
import { ShownOnce } from '../../components/common/ShownOnce';
import { Outdated } from '../../components/onboarding/ApplicationParts';
import { Messages } from '../../i18n/en';
import { useLanguage } from '../../i18n/language';
import { CallbackCard } from './CallbackCard';
import { ReturnUrlCard } from './ReturnUrlCard';
import { refusal } from './refusal';

const maxActiveKeys = 2;
type Uncertain = keyof Messages['integration']['uncertain'];

/**
 * Creating and revoking are plain requests rather than mutations, because the query library keeps a mutation's result
 * for minutes after the page is left. The credential lives only in this page's state and is gone once the page is.
 */
export function IntegrationPage() {
  const { activeMerchant } = useMerchant();
  const { t, errorText } = useLanguage();
  const merchantId = activeMerchant.id;
  const client = useQueryClient();
  const scope = ['integration', merchantId];
  const settings = useQuery({ queryKey: scope, staleTime: 0, queryFn: ({ signal }) => integrationApi.get(merchantId, signal) });
  const [created, setCreated] = useState<CreatedKey | null>(null);
  const [busy, setBusy] = useState('');
  const [error, setError] = useState<{ failure: unknown; uncertain: Uncertain } | null>(null);

  const run = async (name: string, action: () => Promise<unknown>, uncertain: Uncertain) => {
    setBusy(name); setError(null);
    try { await action(); }
    catch (failure) { setError({ failure, uncertain }); }
    finally { setBusy(''); void client.invalidateQueries({ queryKey: scope }); }
  };
  const create = () => run('create', async () => setCreated(await integrationApi.createKey(merchantId)),
    'create');
  const revoke = (keyId: string) => run(keyId, async () => {
    await integrationApi.revokeKey(merchantId, keyId);
    setCreated((shown) => shown?.key.keyId === keyId ? null : shown);
  }, 'revoke');

  return <div className="space-y-6">
    <div><h1 className="text-2xl font-semibold text-slate-100">{t.integration.title}</h1>
      <p className="text-sm text-slate-400 mt-2 max-w-3xl">{t.integration.intro(activeMerchant.name)}</p></div>
    {!settings.data ? settings.isError ? <p role="alert" className="text-rose-300">{t.integration.failed}</p> :
      <p role="status" className="text-slate-400">{t.integration.loading}</p> : <>
        {/* A failed reload must not take away a credential or a message that is shown only once. */}
        {settings.isError && <Outdated />}
        <Card title={t.integration.keys} action={<Button size="sm" variant="outline" disabled={settings.isFetching} onClick={() => void settings.refetch()}>{t.common.refresh}</Button>}>
          {error && <p role="alert" className="text-rose-300 text-sm mb-4">{refusal(error.failure, t.integration.uncertain[error.uncertain], errorText)}</p>}
          {created ? <ShownOnce value={created.credential} texts={t.integration.credential} done={() => setCreated(null)}>
            {t.integration.credential.help}</ShownOnce> :
            <NewKey settings={settings.data} pending={busy === 'create'} disabled={!!busy} create={() => void create()} />}
          <KeyTable keys={settings.data.keys} busy={busy} revoke={(keyId) => void revoke(keyId)} />
          <p className="text-sm text-slate-400 mt-4 max-w-3xl">{t.integration.keysHelp}</p>
        </Card>
        <CallbackCard merchantId={merchantId} />
        <ReturnUrlCard merchantId={merchantId} />
        <Card title={t.integration.settings}>
          <dl className="space-y-3 text-sm">
            <Setting name={t.integration.merchantId} value={settings.data.merchantId} copy={t.integration.copyMerchantId} />
            <Setting name={t.integration.integrationId} value={settings.data.integrationId} copy={t.integration.copyIntegrationId} missing={t.integration.integrationIdMissing} />
            <div><dt className="text-slate-400">{t.integration.credentialLabel}</dt><dd className="text-slate-300">{t.integration.credentialShown}</dd></div>
            <div><dt className="text-slate-400">{t.integration.baseUrl}</dt><dd className="text-slate-300">
              {t.integration.baseUrlHelp(<code className="font-mono">http://127.0.0.1:28080</code>)}</dd></div>
          </dl>
          <p className="text-sm text-slate-400 mt-4 max-w-3xl">{t.integration.paymentsHelp}</p>
        </Card>
      </>}
  </div>;
}

function NewKey({ settings, pending, disabled, create }: { settings: Integration; pending: boolean; disabled: boolean; create: () => void }) {
  const { t } = useLanguage();
  if (settings.operatorManaged) return <p className="text-sm text-slate-300">{t.integration.operatorManaged}</p>;
  if (!settings.enabled) return <p className="text-sm text-amber-300">{t.integration.switchedOff}</p>;
  const full = settings.keys.filter((key) => !key.revokedAt).length >= maxActiveKeys;
  return <div className="space-y-2">
    <Button onClick={create} isLoading={pending} disabled={disabled || full}>{t.integration.create}</Button>
    <p className="text-sm text-slate-400">{full ? t.integration.full :
      t.integration.notFull}</p>
  </div>;
}

function KeyTable({ keys, busy, revoke }: { keys: IntegrationKey[]; busy: string; revoke: (keyId: string) => void }) {
  const { t, formatDate } = useLanguage();
  const [asking, setAsking] = useState('');
  if (!keys.length) return <p className="text-slate-400 mt-5">{t.integration.none}</p>;
  return <div className="data-scroll mt-5" tabIndex={0} role="region" aria-label={t.integration.table}><table className="w-full text-left text-sm">
    <thead className="text-slate-400"><tr><th className="py-2 pr-4">{t.integration.keyId}</th><th className="pr-4">{t.integration.status}</th><th className="pr-4">{t.integration.created}</th>
      <th className="pr-4">{t.integration.revoked}</th><th><span className="sr-only">{t.integration.action}</span></th></tr></thead>
    <tbody>{keys.map((key) => <tr key={key.keyId} className="border-t border-slate-700 text-slate-300">
      <td className="py-3 pr-4 font-mono">{key.keyId}</td>
      <td className="py-3 pr-4"><Badge variant={key.revokedAt ? 'default' : 'success'}>{key.revokedAt ? t.integration.revoked : t.integration.active}</Badge></td>
      <td className="py-3 pr-4 whitespace-nowrap">{formatDate(key.createdAt)}<span className="block text-xs text-slate-400">{t.integration.by(key.createdBy.username)}</span></td>
      <td className="py-3 pr-4 whitespace-nowrap">{key.revokedAt ? <>{formatDate(key.revokedAt)}
        <span className="block text-xs text-slate-400">{t.integration.by(key.revokedBy?.username ?? t.integration.operator)}</span></> : '—'}</td>
      <td className="py-3">{!key.revokedAt && (asking === key.keyId ? <div className="flex flex-wrap items-center gap-2">
        <span>{t.integration.stopsAtOnce}</span>
        <Button size="sm" variant="danger" isLoading={busy === key.keyId} disabled={!!busy} aria-label={t.integration.revokeKeyNow(key.keyId)}
          onClick={() => { setAsking(''); revoke(key.keyId); }}>{t.integration.revokeNow}</Button>
        <Button size="sm" variant="outline" onClick={() => setAsking('')}>{t.common.keep}</Button>
      </div> : <Button size="sm" variant="outline" isLoading={busy === key.keyId} disabled={!!busy} aria-label={t.integration.revokeKey(key.keyId)}
        onClick={() => setAsking(key.keyId)}>{t.integration.revoke}</Button>)}</td>
    </tr>)}</tbody></table></div>;
}

function Setting({ name, value, copy, missing }: { name: string; value: string | null; copy: string; missing?: string }) {
  return <div><dt className="text-slate-400">{name}</dt>
    <dd className="text-slate-300">{value ? <span className="flex items-center gap-2"><code className="font-mono break-all">{value}</code>
      <CopyButton text={value} label={copy} /></span> : missing}</dd></div>;
}
