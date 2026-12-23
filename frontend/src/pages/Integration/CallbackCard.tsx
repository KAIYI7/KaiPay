import { FormEvent, ReactNode, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { callbackApi } from '../../api/callbackApi';
import { Callback, CallbackSettings, CallbackTest, CreatedSecret, TestOutcome } from '../../models/callback';
import { Button } from '../../components/common/Button';
import { Card } from '../../components/common/Card';
import { Input } from '../../components/common/Input';
import { ShownOnce } from '../../components/common/ShownOnce';
import { CallbackBadge } from '../../components/integration/CallbackParts';
import { Outdated } from '../../components/onboarding/ApplicationParts';
import { Messages } from '../../i18n/en';
import { useLanguage } from '../../i18n/language';
import { refusal } from './refusal';

type Run = (name: string, action: () => Promise<unknown>, uncertain: Uncertain) => void;
type Uncertain = keyof Messages['callback']['uncertain'];

/** Like the API keys, these are plain requests, and the signing secret lives only in this component's state. */
export function CallbackCard({ merchantId }: { merchantId: string }) {
  const { t, errorText } = useLanguage();
  const client = useQueryClient();
  const scope = ['integration-callback', merchantId];
  const settings = useQuery({ queryKey: scope, staleTime: 0, queryFn: ({ signal }) => callbackApi.get(merchantId, signal) });
  const [secret, setSecret] = useState<CreatedSecret | null>(null);
  const [outcome, setOutcome] = useState<{ result: TestOutcome; activation: boolean } | null>(null);
  const [busy, setBusy] = useState('');
  const [error, setError] = useState<{ failure: unknown; uncertain: Uncertain } | null>(null);

  const run: Run = async (name, action, uncertain) => {
    setBusy(name); setError(null); setOutcome(null);
    try { await action(); }
    catch (failure) { setError({ failure, uncertain }); }
    finally { setBusy(''); void client.invalidateQueries({ queryKey: scope }); }
  };
  const act = { merchantId, busy, run };
  const test = (activation: boolean) => run(activation ? 'activate' : 'test', async () => setOutcome({ activation,
    result: await (activation ? callbackApi.activate(merchantId) : callbackApi.test(merchantId)) }),
  'test');

  const data = settings.data;
  const open = data?.latest && ['REQUESTED', 'APPROVED'].includes(data.latest.state) ? data.latest : null;
  // While another callback is active, only a decision of an administrator is worth showing.
  const ended = data?.latest && !open && data.latest.id !== data.active?.id &&
    (!data.active || ['REJECTED', 'REVOKED'].includes(data.latest.state)) ? data.latest : null;
  const usable = !!data && data.enabled && !data.operatorManaged;
  return <Card title={t.callback.title} action={<Button size="sm" variant="outline" disabled={settings.isFetching} aria-label={t.callback.refresh}
    onClick={() => void settings.refetch()}>{t.common.refresh}</Button>}>
    <p className="text-sm text-slate-400 mb-4 max-w-3xl">{t.callback.intro}</p>
    {!data ? settings.isError ? <p role="alert" className="text-rose-300">{t.callback.failed}</p> :
      <p role="status" className="text-slate-400">{t.callback.loading}</p> : <div className="space-y-5 text-sm text-slate-300">
        {/* A failed reload must not take away a secret or a message that is shown only once. */}
        {settings.isError && <Outdated />}
        {error && <p role="alert" className="text-rose-300">{refusal(error.failure, t.callback.uncertain[error.uncertain], errorText)}</p>}
        {outcome && <Outcome {...outcome} />}
        {secret && <ShownOnce key={secret.keyId} value={secret.secret} texts={t.callback.secret} done={() => setSecret(null)}>
          {t.callback.secret.help(<code className="font-mono break-all">{secret.keyId}</code>)}</ShownOnce>}
        {data.operatorManaged && <p>{t.callback.operatorManaged}</p>}
        {!data.enabled && <p className="text-amber-300">{t.callback.switchedOff}</p>}
        {data.active && <Active callback={data.active} {...act} usable={usable} rotatable={!!data.rotatableUrl} test={() => test(false)} />}
        {open && <Open callback={open} {...act} usable={usable} hasActive={!!data.active} activate={() => { test(true); }}
          created={setSecret} />}
        {ended && <Ended callback={ended} />}
        {!data.active && data.rotatableUrl && <SetUpAgain url={data.rotatableUrl} {...act} />}
        {!open && usable && <RequestForm {...act} settings={data} />}
        {!!data.tests.length && <Tests tests={data.tests} />}
      </div>}
  </Card>;
}

interface Act { merchantId: string; busy: string; run: Run }

function Address({ callback, children }: { callback: Callback; children?: ReactNode }) {
  return <div className="space-y-2"><p className="flex flex-wrap items-center gap-2"><code className="font-mono text-slate-100 break-all">{callback.url}</code>
    <CallbackBadge state={callback.state} /></p>{children}</div>;
}

function Active({ callback, merchantId, busy, run, usable, rotatable, test }: Act & { callback: Callback; usable: boolean; rotatable: boolean; test: () => void }) {
  const { t } = useLanguage();
  const [asking, setAsking] = useState(false);
  return <section aria-label={t.callback.active} className="space-y-3">
    <Address callback={callback}><p className="text-slate-400">{t.callback.keyId(<code className="font-mono break-all">{callback.keyId}</code>)}</p></Address>
    <div className="flex flex-wrap items-center gap-2">
      {usable && <Button size="sm" variant="outline" isLoading={busy === 'test'} disabled={!!busy} onClick={test}>{t.callback.test}</Button>}
      {rotatable && <Button size="sm" variant="outline" isLoading={busy === 'rotate'} disabled={!!busy}
        onClick={() => run('rotate', () => callbackApi.rotate(merchantId), 'rotate')}>{t.callback.replaceSecret}</Button>}
      {asking ? <><span>{t.callback.disableHelp}</span>
        <Button size="sm" variant="danger" disabled={!!busy} onClick={() => { setAsking(false);
          run('disable', () => callbackApi.disable(merchantId), 'disable'); }}>{t.callback.disableNow}</Button>
        <Button size="sm" variant="outline" onClick={() => setAsking(false)}>{t.common.keep}</Button></> :
        <Button size="sm" variant="outline" isLoading={busy === 'disable'} disabled={!!busy} onClick={() => setAsking(true)}>{t.callback.disable}</Button>}
    </div>
  </section>;
}

function Open({ callback, merchantId, busy, run, usable, hasActive, activate, created }:
  Act & { callback: Callback; usable: boolean; hasActive: boolean; activate: () => void; created: (secret: CreatedSecret | null) => void }) {
  const { t } = useLanguage();
  const approved = callback.state === 'APPROVED';
  return <section aria-label={t.callback.open} className="space-y-3 border-t border-slate-700 pt-4 first:border-t-0 first:pt-0">
    <Address callback={callback}>
      {!approved ? <p>{t.callback.needsApproval}</p> :
        <ol className="list-decimal pl-5 space-y-1 max-w-3xl">
          <li>{t.callback.stepSecret}</li>
          <li>{t.callback.stepActivate}</li>
        </ol>}
      {hasActive && <p className="text-slate-400">{callback.rotation ? t.callback.oldSecretStays : t.callback.oldAddressStays}</p>}
    </Address>
    <div className="flex flex-wrap items-center gap-2">
      {approved && usable && <>
        <Button size="sm" variant={callback.keyId ? 'outline' : 'primary'} isLoading={busy === 'secret'} disabled={!!busy}
          onClick={() => {
            // Even if the answer is lost, the secret on screen may have stopped working.
            created(null);
            run('secret', async () => created(await callbackApi.createSecret(merchantId)),
              'secret');
          }}>
          {callback.keyId ? t.callback.createSecretAgain : t.callback.createSecret}</Button>
        <Button size="sm" variant={callback.keyId ? 'primary' : 'outline'} isLoading={busy === 'activate'} disabled={!!busy || !callback.keyId}
          onClick={activate}>{t.callback.activate}</Button></>}
      <Button size="sm" variant="outline" isLoading={busy === 'withdraw'} disabled={!!busy}
        onClick={() => run('withdraw', async () => { await callbackApi.withdraw(merchantId); created(null); },
          'withdraw')}>{t.callback.withdraw}</Button>
    </div>
  </section>;
}

function Ended({ callback }: { callback: Callback }) {
  const { t } = useLanguage();
  return <section aria-label={t.callback.ended} className="border-t border-slate-700 pt-4 first:border-t-0 first:pt-0"><Address callback={callback}>
    {callback.reasonCode && <p>{t.callback.endedHelp(t.callback.reasons[callback.reasonCode] ?? callback.reasonCode)}</p>}</Address></section>;
}

function SetUpAgain({ url, merchantId, busy, run }: Act & { url: string }) {
  const { t } = useLanguage();
  return <div className="space-y-2"><p>{t.callback.rotatable(<code className="font-mono break-all">{url}</code>)}</p>
    <Button size="sm" variant="outline" isLoading={busy === 'rotate'} disabled={!!busy}
      onClick={() => run('rotate', () => callbackApi.rotate(merchantId), 'rotate')}>
      {t.callback.setUpAgain}</Button></div>;
}

function RequestForm({ settings, merchantId, busy, run }: Act & { settings: CallbackSettings }) {
  const { t } = useLanguage();
  const [url, setUrl] = useState('');
  const submit = (event: FormEvent) => {
    event.preventDefault();
    run('request', async () => { await callbackApi.request(merchantId, url.trim()); setUrl(''); },
      'request');
  };
  return <form className="space-y-3 max-w-xl border-t border-slate-700 pt-4 first:border-t-0 first:pt-0" onSubmit={submit}>
    <Input label={settings.active && settings.rotatableUrl ? t.callback.otherAddress : t.callback.address} id="callback-url" value={url} autoComplete="off" spellCheck={false}
      placeholder={`${settings.allowedOrigins[0] ?? ''}/kaipay/events`}
      helperText={t.callback.addressHelp(settings.allowedOrigins.join(t.callback.originSeparator))}
      onChange={(event) => setUrl(event.target.value)} />
    <Button type="submit" size="sm" isLoading={busy === 'request'} disabled={!!busy || !url.trim()}>{t.callback.request}</Button>
  </form>;
}

function describe(test: CallbackTest, results: Messages['callback']['results']) {
  if (test.proven) return results.proven;
  switch (test.result) {
    case 'ACCEPTED': return results.unproven;
    case 'HTTP_RETRYABLE': case 'HTTP_TERMINAL': return results.refused;
    case 'TIMEOUT': return results.timeout;
    case 'IO_ERROR': return results.unreachable;
    case 'STARTED': return results.running;
    case 'UNKNOWN': return results.unknown;
    default: return results.notSent;
  }
}
function withStatus(test: CallbackTest, results: Messages['callback']['results']) {
  const result = describe(test, results);
  return test.httpStatus ? results.withStatus(result, test.httpStatus) : result;
}

function Outcome({ result, activation }: { result: TestOutcome; activation: boolean }) {
  const good = activation ? result.activated : result.test.proven;
  const { outcomes, results } = useLanguage().t.callback;
  const text = !activation ? outcomes.test : result.activated ? outcomes.activated : result.test.proven ? outcomes.changed : outcomes.notActivated;
  return <p role="status" className={good ? 'text-emerald-300' : 'text-amber-300'}>{text(withStatus(result.test, results))}</p>;
}

function Tests({ tests }: { tests: CallbackTest[] }) {
  const { t, formatDate } = useLanguage();
  return <div><p className="text-slate-400 mb-2">{t.callback.tests}</p>
    <ul aria-label={t.callback.tests} className="space-y-1">{tests.map((test) => <li key={test.eventId}>
      <span className="whitespace-nowrap text-slate-400">{formatDate(test.startedAt)}</span> · {withStatus(test, t.callback.results)}</li>)}</ul></div>;
}
