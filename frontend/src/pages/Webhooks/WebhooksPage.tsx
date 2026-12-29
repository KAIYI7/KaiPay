import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from 'react-router-dom';
import { webhookApi } from '../../api/webhookApi';
import { useMerchant } from '../../context/MerchantContext';
import { WebhookState } from '../../models/webhook';
import { Card } from '../../components/common/Card';
import { OpenedArea } from '../../components/common/OpenedArea';
import { Button } from '../../components/common/Button';
import { useLanguage } from '../../i18n/language';

const states: WebhookState[] = ['PENDING', 'IN_FLIGHT', 'DELIVERED', 'TERMINAL', 'EXHAUSTED', 'CANCELLED'];

export function WebhooksPage() {
  const { activeMerchant } = useMerchant();
  return activeMerchant.id ? <MerchantWebhooks key={activeMerchant.id} merchantId={activeMerchant.id} /> : null;
}

function MerchantWebhooks({ merchantId }: { merchantId: string }) {
  const { t, formatDate } = useLanguage();
  const date = (value: string | null) => value ? formatDate(value) : '—';
  const [page, setPage] = useState(0);
  const [state, setState] = useState<WebhookState | ''>('');
  const [opened, setOpened] = useState<{ id: string } | null>(null);
  const selected = opened?.id ?? null;
  const client = useQueryClient();
  const endpoint = useQuery({ queryKey: ['webhooks', merchantId, 'endpoint'],
    queryFn: ({ signal }) => webhookApi.endpoint(merchantId, signal) });
  const deliveries = useQuery({ queryKey: ['webhooks', merchantId, 'deliveries', page, state],
    queryFn: ({ signal }) => webhookApi.deliveries(merchantId, page, state || undefined, signal) });
  const detail = useQuery({ queryKey: ['webhooks', merchantId, 'detail', selected], enabled: selected !== null,
    queryFn: ({ signal }) => webhookApi.detail(merchantId, selected!, signal) });

  return <div className="space-y-6">
    <div className="flex flex-wrap justify-between items-center gap-4">
      <div><h1 className="text-2xl font-semibold text-slate-100">{t.webhooks.title}</h1>
        <p className="text-sm text-slate-400 mt-2">{t.webhooks.subtitle}</p></div>
      <Button variant="outline" onClick={() => void client.invalidateQueries({ queryKey: ['webhooks', merchantId] })}
        disabled={deliveries.isFetching}>{t.webhooks.refresh}</Button>
    </div>
    <Card title={t.webhooks.enrollment}>
      {endpoint.isError ? <p role="alert" className="text-rose-300">{t.webhooks.endpointFailed}</p> :
        endpoint.isPending ? <p role="status" className="text-slate-400">{t.webhooks.endpointLoading}</p> :
          <p className="text-sm text-slate-100">{endpoint.data.enabled ?
            t.webhooks.enrolled(<span className="font-mono break-all">{endpoint.data.endpointId}</span>) :
            t.webhooks.notEnrolled}</p>}
      <p className="text-sm text-slate-400 mt-3">{t.webhooks.readOnly}</p>
      <details className="mt-4 border-t border-slate-700 pt-3 text-sm text-slate-400">
        <summary className="text-slate-300">{t.webhooks.contract}</summary>
        <p className="mt-3 max-w-prose">{t.webhooks.contractVerify}</p>
        <p className="mt-2 max-w-prose">{t.webhooks.contractAttempts}</p>
      </details>
    </Card>
    <Card title={t.webhooks.history}>
      <label className="text-sm text-slate-300">{t.webhooks.state}
        <select value={state} onChange={(event) => { setState(event.target.value as WebhookState | ''); setPage(0); setOpened(null); }}
          className="block mt-2 w-full sm:w-auto max-w-full bg-slate-900 border border-slate-700 rounded-lg p-2.5">
          <option value="">{t.webhooks.allStates}</option>{states.map((value) => <option key={value}>{value}</option>)}
        </select>
      </label>
      {deliveries.isError ? <p role="alert" className="mt-5 text-rose-300">{t.webhooks.historyFailed}</p> :
        deliveries.isPending ? <p role="status" className="mt-5 text-slate-400">{t.webhooks.historyLoading}</p> : <>
          {!deliveries.data.content.length && <p className="mt-5 text-slate-400">{t.webhooks.none}</p>}
            {!deliveries.data.content.length && <p className="mt-2 text-sm text-slate-400">{state ? t.webhooks.noneFiltered : t.webhooks.noneAtAll}</p>}
          {!!deliveries.data.content.length && <div className="data-scroll mt-5" tabIndex={0} role="region" aria-label={t.webhooks.table}><table className="w-full text-left text-sm">
            <thead className="text-slate-400"><tr><th className="py-2 pr-4">{t.webhooks.event}</th><th className="pr-4">{t.webhooks.payment}</th>
              <th className="pr-4">{t.webhooks.stateAttempts}</th><th className="pr-4">{t.webhooks.timing}</th><th>{t.webhooks.details}</th></tr></thead>
            <tbody>{deliveries.data.content.map((delivery) => <tr key={delivery.id} className="border-t border-slate-700 text-slate-300 align-top">
              <td className="py-3 pr-4"><div>{delivery.type}</div><div className="text-xs font-mono break-all">{delivery.eventId}</div>
                {delivery.refundId && <div className="text-xs mt-1">{t.webhooks.refund(delivery.refundId)}</div>}</td>
              <td className="py-3 pr-4"><Link className="text-emerald-400 underline break-all" to={`/payments/${delivery.paymentId}`}>{delivery.paymentId}</Link></td>
              <td className="py-3 pr-4"><div>{delivery.state} · {delivery.attempts}/8</div><div className="text-xs">{delivery.lastResult || t.webhooks.notAttempted}</div></td>
              <td className="py-3 pr-4 text-xs"><div>{t.webhooks.occurred(date(delivery.occurredAt))}</div><div>{t.webhooks.nextRetry(date(delivery.nextAttemptAt))}</div>
                <div>{t.webhooks.delivered(date(delivery.deliveredAt))}</div></td>
              <td className="py-3"><Button size="sm" variant="outline" onClick={() => setOpened({ id: delivery.id })}
                aria-label={t.webhooks.inspectEvent(delivery.eventId)}>{t.webhooks.inspect}</Button></td>
            </tr>)}</tbody>
          </table></div>}
          <div className="flex flex-wrap items-center justify-between gap-3 mt-5 text-sm text-slate-400">
            <span>{t.webhooks.summary(deliveries.data.totalElements, page + 1, Math.max(1, deliveries.data.totalPages))}</span>
            <div className="flex gap-2"><Button size="sm" variant="outline" disabled={page === 0} onClick={() => { setPage(page - 1); setOpened(null); }}>{t.common.previous}</Button>
              <Button size="sm" variant="outline" disabled={deliveries.data.last} onClick={() => { setPage(page + 1); setOpened(null); }}>{t.common.next}</Button></div>
          </div>
        </>}
    </Card>
    {opened && <OpenedArea key={opened.id} of={opened} loads label={t.webhooks.attempts}><Card title={t.webhooks.attempts} action={<Button size="sm" variant="ghost" onClick={() => setOpened(null)}>{t.webhooks.closeDetails}</Button>}>
      {detail.isError ? <p role="alert" className="text-rose-300">{t.webhooks.detailsFailed}</p> : detail.isPending ?
        <p role="status">{t.webhooks.attemptsLoading}</p> : detail.data && <>
          <dl className="grid grid-cols-1 sm:grid-cols-2 gap-3 text-sm text-slate-300 break-all">
            <div><dt className="text-slate-400">{t.webhooks.event}</dt><dd>{detail.data.delivery.type} · v{detail.data.delivery.version}</dd><dd>{detail.data.delivery.eventId}</dd></div>
            <div><dt className="text-slate-400">{t.webhooks.endpointKey}</dt><dd>{detail.data.delivery.endpointId}</dd><dd>{detail.data.delivery.keyId}</dd></div>
            <div><dt className="text-slate-400">{t.webhooks.expires}</dt><dd>{date(detail.data.delivery.expiresAt)}</dd></div>
            <div><dt className="text-slate-400">{t.webhooks.deliveryId}</dt><dd>{detail.data.delivery.id}</dd></div>
          </dl>
          {!detail.data.attempts.length ? <p className="mt-4 text-slate-400">{t.webhooks.noAttempts}</p> :
            <ol className="mt-5 space-y-3">{detail.data.attempts.map((attempt) => <li key={attempt.ordinal} className="border-t border-slate-700 pt-3 text-sm text-slate-300">
              <div>{t.webhooks.attempt(attempt.ordinal)} · {attempt.result} · HTTP {attempt.httpStatus ?? '—'} · {attempt.durationMs ?? '—'} ms</div>
              <div className="text-xs text-slate-400">{t.webhooks.attemptTiming(date(attempt.startedAt), date(attempt.completedAt))}</div>
            </li>)}</ol>}
        </>}
    </Card></OpenedArea>}
  </div>;
}
