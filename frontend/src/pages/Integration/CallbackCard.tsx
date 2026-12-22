import { FormEvent, ReactNode, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { callbackApi } from '../../api/callbackApi';
import { Callback, CallbackSettings, CallbackTest, CreatedSecret, TestOutcome } from '../../models/callback';
import { Button } from '../../components/common/Button';
import { Card } from '../../components/common/Card';
import { Input } from '../../components/common/Input';
import { ShownOnce } from '../../components/common/ShownOnce';
import { CallbackBadge, callbackReasons } from '../../components/integration/CallbackParts';
import { Outdated } from '../../components/onboarding/ApplicationParts';
import { formatDate } from '../../utils/formatters';
import { refusal } from './refusal';

type Run = (name: string, action: () => Promise<unknown>, uncertain: string) => void;
const checkStatus = 'Check the status below before you try again.';

/** Like the API keys, these are plain requests, and the signing secret lives only in this component's state. */
export function CallbackCard({ merchantId }: { merchantId: string }) {
  const client = useQueryClient();
  const scope = ['integration-callback', merchantId];
  const settings = useQuery({ queryKey: scope, staleTime: 0, queryFn: ({ signal }) => callbackApi.get(merchantId, signal) });
  const [secret, setSecret] = useState<CreatedSecret | null>(null);
  const [outcome, setOutcome] = useState<{ result: TestOutcome; activation: boolean } | null>(null);
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');

  const run: Run = async (name, action, uncertain) => {
    setBusy(name); setError(''); setOutcome(null);
    try { await action(); }
    catch (failure) { setError(refusal(failure, uncertain)); }
    finally { setBusy(''); void client.invalidateQueries({ queryKey: scope }); }
  };
  const act = { merchantId, busy, run };
  const test = (activation: boolean) => run(activation ? 'activate' : 'test', async () => setOutcome({ activation,
    result: await (activation ? callbackApi.activate(merchantId) : callbackApi.test(merchantId)) }),
  `KaiPay could not confirm the result of the test. ${checkStatus}`);

  const data = settings.data;
  const open = data?.latest && ['REQUESTED', 'APPROVED'].includes(data.latest.state) ? data.latest : null;
  // While another callback is active, only a decision of an administrator is worth showing.
  const ended = data?.latest && !open && data.latest.id !== data.active?.id &&
    (!data.active || ['REJECTED', 'REVOKED'].includes(data.latest.state)) ? data.latest : null;
  const usable = !!data && data.enabled && !data.operatorManaged;
  return <Card title="Callback" action={<Button size="sm" variant="outline" disabled={settings.isFetching} aria-label="Refresh the callback"
    onClick={() => void settings.refetch()}>Refresh</Button>}>
    <p className="text-sm text-slate-400 mb-4 max-w-3xl">KaiPay can tell your server about a payment result instead of waiting to be asked. Every message is
      signed. Your server should still be able to ask for the status, because a message can be late, repeated or lost.</p>
    {!data ? settings.isError ? <p role="alert" className="text-rose-300">Callback settings could not be loaded.</p> :
      <p role="status" className="text-slate-400">Loading callback settings…</p> : <div className="space-y-5 text-sm text-slate-300">
        {/* A failed reload must not take away a secret or a message that is shown only once. */}
        {settings.isError && <Outdated retry="Choose Refresh" />}
        {error && <p role="alert" className="text-rose-300">{error}</p>}
        {outcome && <Outcome {...outcome} />}
        {secret && <ShownOnce key={secret.keyId} name="signing secret" value={secret.secret} done={() => setSecret(null)}
          lost="If it is lost, create it again. The lost one then never works.">Store it in your server&apos;s private settings, together with
          the key ID <code className="font-mono break-all">{secret.keyId}</code>. Your server uses it to check that a message comes from KaiPay.</ShownOnce>}
        {data.operatorManaged && <p>An operator manages this merchant&apos;s callback, so it cannot be changed here.</p>}
        {!data.enabled && <p className="text-amber-300">Callbacks are switched off in this KaiPay installation, so none are sent now. Results of the last 24 hours
          are sent to an active callback once the operator switches them on.</p>}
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
  const [asking, setAsking] = useState(false);
  return <section aria-label="Active callback" className="space-y-3">
    <Address callback={callback}><p className="text-slate-400">Key ID <code className="font-mono break-all">{callback.keyId}</code></p></Address>
    <div className="flex flex-wrap items-center gap-2">
      {usable && <Button size="sm" variant="outline" isLoading={busy === 'test'} disabled={!!busy} onClick={test}>Send a test</Button>}
      {rotatable && <Button size="sm" variant="outline" isLoading={busy === 'rotate'} disabled={!!busy}
        onClick={() => run('rotate', () => callbackApi.rotate(merchantId), `KaiPay could not confirm whether this was started. ${checkStatus}`)}>Replace the signing secret</Button>}
      {asking ? <><span>KaiPay stops sending to this address. Results not delivered yet are not sent later.</span>
        <Button size="sm" variant="danger" disabled={!!busy} onClick={() => { setAsking(false);
          run('disable', () => callbackApi.disable(merchantId), `KaiPay could not confirm whether the callback was disabled. ${checkStatus}`); }}>Disable now</Button>
        <Button size="sm" variant="outline" onClick={() => setAsking(false)}>Keep</Button></> :
        <Button size="sm" variant="outline" isLoading={busy === 'disable'} disabled={!!busy} onClick={() => setAsking(true)}>Disable</Button>}
    </div>
  </section>;
}

function Open({ callback, merchantId, busy, run, usable, hasActive, activate, created }:
  Act & { callback: Callback; usable: boolean; hasActive: boolean; activate: () => void; created: (secret: CreatedSecret | null) => void }) {
  const approved = callback.state === 'APPROVED';
  return <section aria-label="Callback being set up" className="space-y-3 border-t border-slate-700 pt-4 first:border-t-0 first:pt-0">
    <Address callback={callback}>
      {!approved ? <p>An administrator has to approve this address first. Nothing is sent to it before that.</p> :
        <ol className="list-decimal pl-5 space-y-1 max-w-3xl">
          <li>Create the signing secret and store it in your server.</li>
          <li>Test and activate. KaiPay sends one test message, and your server must answer it with the proof described in the webhook
            documentation. Only then does KaiPay send payment results here.</li>
        </ol>}
      {hasActive && <p className="text-slate-400">{callback.rotation ? 'The old signing secret' : 'The active address'} stays in use until this one is activated.
        Results not delivered by then are not sent later.</p>}
    </Address>
    <div className="flex flex-wrap items-center gap-2">
      {approved && usable && <>
        <Button size="sm" variant={callback.keyId ? 'outline' : 'primary'} isLoading={busy === 'secret'} disabled={!!busy}
          onClick={() => {
            // Even if the answer is lost, the secret on screen may have stopped working.
            created(null);
            run('secret', async () => created(await callbackApi.createSecret(merchantId)),
              'KaiPay could not confirm whether the signing secret was made. Create it again: it was not shown.');
          }}>
          {callback.keyId ? 'Create the secret again' : 'Create signing secret'}</Button>
        <Button size="sm" variant={callback.keyId ? 'primary' : 'outline'} isLoading={busy === 'activate'} disabled={!!busy || !callback.keyId}
          onClick={activate}>Test and activate</Button></>}
      <Button size="sm" variant="outline" isLoading={busy === 'withdraw'} disabled={!!busy}
        onClick={() => run('withdraw', async () => { await callbackApi.withdraw(merchantId); created(null); },
          `KaiPay could not confirm whether the request was withdrawn. ${checkStatus}`)}>Withdraw</Button>
    </div>
  </section>;
}

function Ended({ callback }: { callback: Callback }) {
  return <section aria-label="Last request" className="border-t border-slate-700 pt-4 first:border-t-0 first:pt-0"><Address callback={callback}>
    {callback.reasonCode && <p>{callbackReasons[callback.reasonCode] ?? callback.reasonCode}. You can ask again below.</p>}</Address></section>;
}

function SetUpAgain({ url, merchantId, busy, run }: Act & { url: string }) {
  return <div className="space-y-2"><p>The last active address, <code className="font-mono break-all">{url}</code>, needs no new approval.</p>
    <Button size="sm" variant="outline" isLoading={busy === 'rotate'} disabled={!!busy}
      onClick={() => run('rotate', () => callbackApi.rotate(merchantId), `KaiPay could not confirm whether this was started. ${checkStatus}`)}>
      Set it up again</Button></div>;
}

function RequestForm({ settings, merchantId, busy, run }: Act & { settings: CallbackSettings }) {
  const [url, setUrl] = useState('');
  const submit = (event: FormEvent) => {
    event.preventDefault();
    run('request', async () => { await callbackApi.request(merchantId, url.trim()); setUrl(''); },
      `KaiPay could not confirm whether the request was sent. ${checkStatus}`);
  };
  return <form className="space-y-3 max-w-xl border-t border-slate-700 pt-4 first:border-t-0 first:pt-0" onSubmit={submit}>
    <Input label={settings.active && settings.rotatableUrl ? 'Another address' : 'Address of your server'} id="callback-url" value={url} autoComplete="off" spellCheck={false}
      placeholder={`${settings.allowedOrigins[0] ?? ''}/kaipay/events`}
      helperText={`It must start with ${settings.allowedOrigins.join(' or ')}, followed by a path. An administrator has to approve it.`}
      onChange={(event) => setUrl(event.target.value)} />
    <Button type="submit" size="sm" isLoading={busy === 'request'} disabled={!!busy || !url.trim()}>Request approval</Button>
  </form>;
}

function describe(test: CallbackTest) {
  if (test.proven) return 'Your server proved that it has the secret';
  switch (test.result) {
    case 'ACCEPTED': return 'Your server answered, but without the right proof';
    case 'HTTP_RETRYABLE': case 'HTTP_TERMINAL': return 'Your server refused the message';
    case 'TIMEOUT': return 'Your server did not answer in time';
    case 'IO_ERROR': return 'KaiPay could not connect to your server';
    case 'STARTED': return 'Still running';
    case 'UNKNOWN': return 'KaiPay stopped before it could note the result';
    default: return 'The test could not be sent';
  }
}
const withStatus = (test: CallbackTest) => describe(test) + (test.httpStatus ? ` (HTTP ${test.httpStatus})` : '');

function Outcome({ result, activation }: { result: TestOutcome; activation: boolean }) {
  const good = activation ? result.activated : result.test.proven;
  return <p role="status" className={good ? 'text-emerald-300' : 'text-amber-300'}>{withStatus(result.test)}.
    {activation && (result.activated ? ' The callback is active.' : result.test.proven ?
      ' It was not activated, because something changed during the test. Check the status below.' : ' The callback was not activated.')}</p>;
}

function Tests({ tests }: { tests: CallbackTest[] }) {
  return <div><p className="text-slate-400 mb-2">Last tests</p>
    <ul aria-label="Last tests" className="space-y-1">{tests.map((test) => <li key={test.eventId}>
      <span className="whitespace-nowrap text-slate-400">{formatDate(test.startedAt)}</span> · {withStatus(test)}</li>)}</ul></div>;
}
