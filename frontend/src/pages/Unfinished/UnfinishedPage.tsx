import { useQuery } from '@tanstack/react-query';
import { useSearchParams } from 'react-router-dom';
import { unfinishedApi } from '../../api/unfinishedApi';
import { UnfinishedNext, UnfinishedPayment } from '../../models/unfinished';
import { Button } from '../../components/common/Button';
import { Card } from '../../components/common/Card';
import { CopyButton } from '../../components/common/CopyButton';
import { Outdated, Pager } from '../../components/onboarding/ApplicationParts';
import { formatDate, truncateId } from '../../utils/formatters';

/** Why KaiPay sends the event no more. The last delivery may still be on its way. */
const leftAlone: Record<Exclude<UnfinishedNext, 'IN_OUTBOX' | 'SEND_AGAIN'>, string> = {
  NO_ANSWER: 'The simulated provider was asked at least three times and never answered. That is not a refusal.',
  TOO_OLD: 'There is no answer, and KaiPay asks again only within 24 hours.',
  USED_UP: 'Its event was sent again as often as allowed.',
  SWITCHED_OFF: 'Sending events again is switched off.',
  UNCLEAR_RECORD: 'Its records are from an old version, or contradict each other.',
  NO_EVENT: 'Its event is missing or incomplete, or was given up before Kafka.',
};

function next(payment: UnfinishedPayment) {
  if (payment.next === 'IN_OUTBOX') return 'Its event is waiting to be sent.';
  if (payment.next === 'SEND_AGAIN') return payment.nextAt && new Date(payment.nextAt) > new Date() ?
    `If it is still unfinished, its event is sent again after ${formatDate(payment.nextAt)}.` : 'Its event is due to be sent again. If many are due, this can take a while.';
  return <><span className="font-semibold text-amber-300">No further try.</span> {leftAlone[payment.next] ?? payment.next}</>;
}
function answer({ status, answer: code, timesAsked }: UnfinishedPayment) {
  if (code === 'NONE') return status === 'CREATED' ? 'Provider not asked yet' : 'No record of an answer';
  if (code === 'UNRESOLVED') return timesAsked ? `No answer, asked ${timesAsked === 1 ? 'once' : `${timesAsked} times`}` : 'No answer yet';
  return <>Answer: <span className="font-mono">{code}</span></>;
}
function Id({ value, name }: { value: string; name: string }) {
  return <span className="inline-flex items-center gap-1 font-mono" title={value}>{truncateId(value, 8)}<CopyButton text={value} label={`Copy the ${name} ${value}`} /></span>;
}

/** Only shows them. An event is sent again by the server alone. */
export function UnfinishedPage() {
  const [search, setSearch] = useSearchParams();
  const page = /^\d{1,2}$|^100$/.test(search.get('page') ?? '') ? Number(search.get('page')) : 0;
  const list = useQuery({ queryKey: ['unfinished-payments', page], staleTime: 0, queryFn: ({ signal }) => unfinishedApi.list(page, signal) });

  return <div className="space-y-6">
    <div><h1 className="text-2xl font-semibold text-slate-100">Unfinished payments</h1>
      <p className="text-sm text-slate-400 mt-2 max-w-3xl">Payments of all merchants without a final result, the oldest first. A new one is here for a moment too.
        If a failure stopped one, KaiPay sends its event again by itself, usually three times at most. There is nothing to press.</p></div>
    <Card title="Payments" action={<Button size="sm" variant="outline" disabled={list.isFetching} onClick={() => void list.refetch()}>Refresh</Button>}>
      {!list.data ? list.isError ? <p role="alert" className="text-rose-300">Unfinished payments could not be loaded.</p> :
        <p role="status" className="text-slate-400">Loading unfinished payments…</p> : <>
          {list.isError && <div className="mb-5"><Outdated /></div>}
          {!list.data.content.length ? <p className="text-slate-400">{page ? 'There is nothing on this page.' : 'Every payment has a final result.'}</p> :
            <div className="data-scroll" tabIndex={0} role="region" aria-label="Unfinished payments table"><table className="w-full text-left text-sm">
              <thead className="text-slate-400"><tr><th className="py-2 pr-4">Payment and merchant</th><th className="pr-4">State and answer</th>
                <th className="pr-4">Created</th><th className="pr-4">Sent again</th><th>What happens next</th></tr></thead>
              <tbody>{list.data.content.map((item) => <tr key={item.paymentId} className="border-t border-slate-700 text-slate-300 align-top">
                <td className="py-3 pr-4 whitespace-nowrap"><Id value={item.paymentId} name="payment ID" />
                  <span className="block text-xs text-slate-400">Merchant <Id value={item.merchantId} name="merchant ID" /></span></td>
                <td className="py-3 pr-4"><span className="font-mono">{item.status}</span><span className="block text-xs text-slate-400">{answer(item)}</span></td>
                <td className="py-3 pr-4 whitespace-nowrap">{formatDate(item.createdAt)}</td>
                <td className="py-3 pr-4 whitespace-nowrap">{item.sentAgainAt ? <>{item.timesSentAgain === 1 ? 'Once' : `${item.timesSentAgain} times`}
                  <span className="block text-xs text-slate-400">last {formatDate(item.sentAgainAt)}</span></> : 'Never'}</td>
                <td className="py-3 min-w-[16rem]">{next(item)}</td>
              </tr>)}</tbody></table></div>}
          <Pager total={`${list.data.totalElements} ${list.data.totalElements === 1 ? 'payment' : 'payments'}`} page={page} last={list.data.last}
            setPage={(to) => setSearch(to > 0 ? { page: String(to) } : {})} />
        </>}
    </Card>
  </div>;
}
