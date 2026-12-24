import { FormEvent, ReactNode, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { returnUrlApi } from '../../api/returnUrlApi';
import { ReturnUrl, ReturnUrlSettings } from '../../models/returnUrl';
import { Button } from '../../components/common/Button';
import { Card } from '../../components/common/Card';
import { Input } from '../../components/common/Input';
import { ReturnUrlBadge } from '../../components/integration/ReturnUrlBadge';
import { Outdated } from '../../components/onboarding/ApplicationParts';
import { useLanguage } from '../../i18n/language';
import { refusal } from './refusal';

type Action = 'request' | 'withdraw' | 'remove';

/** Where the payer's page leads back to. */
export function ReturnUrlCard({ merchantId }: { merchantId: string }) {
  const { t, errorText } = useLanguage();
  const client = useQueryClient();
  const scope = ['integration-return-url', merchantId];
  const settings = useQuery({ queryKey: scope, staleTime: 0, queryFn: ({ signal }) => returnUrlApi.get(merchantId, signal) });
  const [busy, setBusy] = useState<Action | ''>('');
  const [error, setError] = useState<{ failure: unknown; action: Action } | null>(null);
  const [asking, setAsking] = useState('');

  const run = async (action: Action, work: () => Promise<unknown>) => {
    setBusy(action); setError(null); setAsking('');
    try { await work(); return true; }
    catch (failure) { setError({ failure, action }); return false; }
    finally { setBusy(''); void client.invalidateQueries({ queryKey: scope }); }
  };

  const data = settings.data;
  return <Card title={t.returnUrl.title} action={<Button size="sm" variant="outline" disabled={settings.isFetching} aria-label={t.returnUrl.refresh}
    onClick={() => void settings.refetch()}>{t.common.refresh}</Button>}>
    <p className="text-sm text-slate-400 mb-4 max-w-3xl">{t.returnUrl.intro}</p>
    {!data ? settings.isError ? <p role="alert" className="text-rose-300">{t.returnUrl.failed}</p> :
      <p role="status" className="text-slate-400">{t.returnUrl.loading}</p> : <div className="space-y-5 text-sm text-slate-300">
        {settings.isError && <Outdated />}
        {error && <p role="alert" className="text-rose-300">{refusal(error.failure, t.returnUrl.uncertain[error.action], errorText)}</p>}
        {!data.enabled && <p className="text-amber-300">{t.returnUrl.switchedOff}</p>}
        {data.refused && <Address address={data.refused} label={t.returnUrl.refused}>
          {data.refused.reasonCode && <p>{t.returnUrl.refusedHelp(t.callback.reasons[data.refused.reasonCode] ?? data.refused.reasonCode)}</p>}</Address>}
        {data.approved && <Address address={data.approved} label={t.returnUrl.approved}>
          {data.enabled && !data.shown && <p className="text-amber-300">{t.returnUrl.notShown}</p>}
          <div className="flex flex-wrap items-center gap-2">
            {asking === data.approved.id ? <><span>{t.returnUrl.removeHelp}</span>
              <Button size="sm" variant="danger" disabled={!!busy} onClick={() => void run('remove', () => returnUrlApi.remove(merchantId, asking))}>{t.returnUrl.removeNow}</Button>
              <Button size="sm" variant="outline" onClick={() => setAsking('')}>{t.common.keep}</Button></> :
              <Button size="sm" variant="outline" isLoading={busy === 'remove'} disabled={!!busy} aria-label={t.returnUrl.removeAddress} onClick={() => setAsking(data.approved!.id)}>{t.returnUrl.remove}</Button>}
          </div>
        </Address>}
        {data.open && <Address address={data.open} label={t.returnUrl.open}>
          <p>{t.returnUrl.needsApproval}{data.approved && data.shown && <> {t.returnUrl.oldStays}</>}</p>
          <Button size="sm" variant="outline" isLoading={busy === 'withdraw'} disabled={!!busy} aria-label={t.returnUrl.withdraw}
            onClick={() => void run('withdraw', () => returnUrlApi.withdraw(merchantId, data.open!.id))}>{t.callback.withdraw}</Button>
        </Address>}
        {!data.open && data.enabled && <RequestForm settings={data} busy={busy}
          request={(url) => run('request', () => returnUrlApi.request(merchantId, url))} />}
      </div>}
  </Card>;
}

function Address({ address, label, children }: { address: ReturnUrl; label: string; children: ReactNode }) {
  return <section aria-label={label} className="space-y-2 border-t border-slate-700 pt-4 first:border-t-0 first:pt-0">
    <p className="flex flex-wrap items-center gap-2"><code className="font-mono text-slate-100 break-all">{address.url}</code>
      <ReturnUrlBadge state={address.state} /></p>{children}</section>;
}

function RequestForm({ settings, busy, request }: { settings: ReturnUrlSettings; busy: string; request: (url: string) => Promise<boolean> }) {
  const { t } = useLanguage();
  const [url, setUrl] = useState('');
  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (await request(url.trim())) setUrl('');
  };
  return <form className="space-y-3 max-w-xl border-t border-slate-700 pt-4 first:border-t-0 first:pt-0" onSubmit={(event) => void submit(event)}>
    <Input label={settings.approved ? t.returnUrl.otherPage : t.returnUrl.page} id="return-url" value={url} autoComplete="off" spellCheck={false}
      placeholder={`${settings.allowedOrigins[0] ?? ''}/`} helperText={t.callback.addressHelp(settings.allowedOrigins.join(t.callback.originSeparator))}
      onChange={(event) => setUrl(event.target.value)} />
    <Button type="submit" size="sm" isLoading={busy === 'request'} disabled={!!busy || !url.trim()}>{t.returnUrl.request}</Button>
  </form>;
}
