import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from 'react-router-dom';
import { payoutApi } from '../../api/payoutApi';
import { useMerchant } from '../../context/MerchantContext';
import { PayoutItem, PayoutStatus } from '../../models/payout';
import { Badge } from '../../components/common/Badge';
import { Button } from '../../components/common/Button';
import { Card } from '../../components/common/Card';
import { OpenedArea } from '../../components/common/OpenedArea';
import { useLanguage } from '../../i18n/language';
import { formatCentsToCurrency } from '../../utils/formatters';

const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const variants: Record<PayoutStatus, 'info' | 'success' | 'danger'> = { PENDING: 'info', PAID: 'success', FAILED: 'danger' };

export function PayoutsPage({ admin = false }: { admin?: boolean }) {
  const { activeMerchant } = useMerchant();
  const { t } = useLanguage();
  const [draft, setDraft] = useState('');
  const [scope, setScope] = useState('');
  const merchantId = admin ? scope : activeMerchant.id;
  return <div className="space-y-6">
    <div><h1 className="text-2xl font-semibold text-slate-100">{t.payouts.title}</h1>
      <p className="text-sm text-slate-400 mt-2">{t.payouts.subtitle}</p></div>
    <Card title={t.payouts.how}><p className="text-sm text-slate-300">{t.payouts.howLines}</p>
      <p className="text-sm text-slate-400 mt-2">{t.payouts.howNotes}</p></Card>
    {admin && <Card title="Operator diagnostics"><form onSubmit={(event) => { event.preventDefault(); if (uuid.test(draft)) setScope(draft.toLowerCase()); }} className="flex flex-wrap gap-3 items-end">
      <label className="text-sm text-slate-300">Merchant UUID<input aria-label="Merchant UUID" value={draft} onChange={(event) => { setDraft(event.target.value); setScope(''); }}
        className="block bg-slate-900 border border-slate-700 rounded p-2 mt-1 w-80 max-w-full" spellCheck={false} /></label>
      <Button type="submit" variant="outline" disabled={!uuid.test(draft)}>View payouts</Button>
    </form></Card>}
    {merchantId ? <ScopedPayouts key={`${admin ? 'admin' : 'merchant'}:${merchantId}`} merchantId={merchantId} admin={admin} /> :
      <p className="text-slate-400">{admin ? 'Enter one merchant UUID to view its payouts.' : t.payouts.noMembership}</p>}
  </div>;
}

function StatusBadge({ status }: { status: PayoutStatus }) {
  return <Badge variant={variants[status]}>{status}</Badge>;
}

function Pager({ list, total, page, last, setPage }: { list: 'payouts' | 'items'; total: number; page: number; last: boolean; setPage: (page: number) => void }) {
  const { t } = useLanguage();
  const texts = t.payouts.pages[list];
  return <div className="flex flex-wrap items-center justify-between gap-3 mt-4 text-sm text-slate-400"><span>{texts.total(total)} · {t.common.page(page + 1)}</span>
    <div className="flex gap-2"><Button size="sm" variant="outline" disabled={!page} onClick={() => setPage(page - 1)}>{texts.previous}</Button>
      <Button size="sm" variant="outline" disabled={last || page >= 100} onClick={() => setPage(page + 1)}>{texts.next}</Button></div></div>;
}

function ScopedPayouts({ merchantId, admin }: { merchantId: string; admin: boolean }) {
  const { t, formatDate } = useLanguage();
  const [page, setPage] = useState(0);
  const [selected, setSelected] = useState<{ id: string } | null>(null);
  const queryClient = useQueryClient();
  const scope = ['payouts', admin ? 'admin' : 'merchant', merchantId];
  // Refresh the open statement with the list, or the two could show different statuses. Payout lines never change.
  const refresh = () => Promise.all(['list', 'detail'].map((part) => queryClient.invalidateQueries({ queryKey: [...scope, part] })));
  const payouts = useQuery({ queryKey: [...scope, 'list', page],
    queryFn: ({ signal }) => payoutApi.list(merchantId, admin, page, signal) });
  return <>
    <Card title={t.payouts.history} action={<Button size="sm" variant="outline" disabled={payouts.isFetching} onClick={refresh}>{t.common.refresh}</Button>}>
      {payouts.isError ? <p role="alert" className="text-rose-300">{t.payouts.failed}</p> : payouts.isPending ?
        <p role="status">{t.payouts.loading}</p> : <>
          {!payouts.data.content.length ? <p className="text-slate-400">{t.payouts.none}</p> :
            <div className="data-scroll" tabIndex={0} role="region" aria-label={t.payouts.table}><table className="w-full text-left text-sm"><thead className="text-slate-400"><tr>
              <th className="py-2 pr-4">{t.payouts.cutoff}</th><th className="pr-4 text-right">{t.payouts.amount}</th><th className="pr-4">{t.payouts.status}</th><th className="pr-4">{t.payouts.items}</th><th className="pr-4">{t.payouts.completed}</th><th>{t.payouts.statement}</th></tr></thead>
              <tbody>{payouts.data.content.map((payout) => <tr key={payout.payoutId} className="border-t border-slate-700 text-slate-300">
                <td className="py-3 pr-4 whitespace-nowrap">{formatDate(payout.cutoffExclusive)}</td>
                <td className="py-3 pr-4 text-right font-semibold tabular-nums whitespace-nowrap text-slate-100">{formatCentsToCurrency(payout.amountCents, payout.currency)}</td>
                <td className="py-3 pr-4"><StatusBadge status={payout.status} /></td>
                <td className="py-3 pr-4 tabular-nums">{payout.itemCount}</td>
                <td className="py-3 pr-4 whitespace-nowrap">{formatDate(payout.completedAt || '')}</td>
                <td className="py-3"><Button size="sm" variant="outline" onClick={() => setSelected({ id: payout.payoutId })} aria-label={t.payouts.viewPayout(payout.payoutId)}>{t.payouts.view}</Button></td>
              </tr>)}</tbody></table></div>}
          <Pager list="payouts" total={payouts.data.totalElements} page={page} last={payouts.data.last} setPage={(next) => { setPage(next); setSelected(null); }} />
        </>}
    </Card>
    {selected && <OpenedArea key={selected.id} of={selected} loads label={t.payouts.statementTitle}><PayoutStatement merchantId={merchantId} admin={admin} payoutId={selected.id} close={() => setSelected(null)} /></OpenedArea>}
  </>;
}

function PayoutStatement({ merchantId, admin, payoutId, close }: { merchantId: string; admin: boolean; payoutId: string; close: () => void }) {
  const { t, formatDate } = useLanguage();
  const [page, setPage] = useState(0);
  const scope = ['payouts', admin ? 'admin' : 'merchant', merchantId];
  const detail = useQuery({ queryKey: [...scope, 'detail', payoutId], queryFn: ({ signal }) => payoutApi.detail(merchantId, admin, payoutId, signal), staleTime: 0 });
  // The lines of a payout never change after it is created; only its status does.
  const items = useQuery({ queryKey: [...scope, 'items', payoutId, page], queryFn: ({ signal }) => payoutApi.items(merchantId, admin, payoutId, page, signal), staleTime: Infinity });
  return <Card title={t.payouts.statementTitle} action={<Button size="sm" variant="ghost" onClick={close}>{t.payouts.closeStatement}</Button>}>
    {detail.isError ? <p role="alert" className="text-rose-300">{t.payouts.detailsFailed}</p> : detail.isPending ? <p role="status">{t.payouts.detailsLoading}</p> : <>
      <div className="flex flex-wrap items-center gap-3"><span className="text-2xl font-semibold tabular-nums text-slate-100">{formatCentsToCurrency(detail.data.amountCents, detail.data.currency)}</span>
        <StatusBadge status={detail.data.status} /></div>
      <p className="text-sm text-slate-300 mt-2">{t.payouts.meanings[detail.data.status]}</p>
      <dl className="grid grid-cols-1 sm:grid-cols-2 gap-3 mt-4 text-sm text-slate-300">
        <div><dt className="text-slate-400">{t.payouts.payoutId}</dt><dd className="font-mono break-all">{detail.data.payoutId}</dd></div>
        <div><dt className="text-slate-400">{t.payouts.before}</dt><dd>{formatDate(detail.data.cutoffExclusive)}</dd></div>
        <div><dt className="text-slate-400">{t.payouts.created}</dt><dd>{formatDate(detail.data.createdAt)}</dd></div>
        <div><dt className="text-slate-400">{t.payouts.completed}</dt><dd>{formatDate(detail.data.completedAt || '')}</dd></div>
      </dl></>}
    {items.isError ? <p role="alert" className="text-rose-300 mt-4">{t.payouts.itemsFailed}</p> : items.isPending ? <p role="status" className="mt-4">{t.payouts.itemsLoading}</p> : <>
      <div className="data-scroll mt-5" tabIndex={0} role="region" aria-label={t.payouts.itemsTable}><table className="w-full text-left text-sm"><thead className="text-slate-400"><tr>
        <th className="py-2 pr-4">{t.payouts.item}</th><th className="pr-4">{t.payouts.posted}</th><th className="text-right">{t.payouts.netAmount}</th></tr></thead>
        <tbody>{items.data.content.map((item) => <tr key={item.journalId} className="border-t border-slate-700 text-slate-300 align-top">
          <td className="py-3 pr-4"><ItemSource item={item} admin={admin} /></td>
          <td className="py-3 pr-4 whitespace-nowrap">{formatDate(item.postedAt)}</td>
          <td className={`py-3 text-right font-semibold tabular-nums whitespace-nowrap ${item.amountCents < 0 ? 'text-purple-300' : 'text-slate-100'}`}>{formatCentsToCurrency(item.amountCents, item.currency)}</td>
        </tr>)}</tbody></table></div>
      <p className="text-xs text-slate-400 mt-3">{t.payouts.itemsHelp}</p>
      <Pager list="items" total={items.data.totalElements} page={page} last={items.data.last} setPage={setPage} />
    </>}
  </Card>;
}

/** A refund links to its payment, where refunds are listed. Operators have no merchant payment page to open. */
function ItemSource({ item, admin }: { item: PayoutItem; admin: boolean }) {
  const { t } = useLanguage();
  if (item.sourceType === 'SETTLEMENT') {
    return <><div>{t.payouts.returned}</div><div className="font-mono text-xs text-slate-400 break-all">{item.returnedPayoutId}</div></>;
  }
  return <><div>{item.sourceType === 'PAYMENT_REFUND' ? t.payouts.refund : t.payouts.capture}</div>
    {item.paymentId && (admin ? <div className="font-mono text-xs text-slate-400 break-all">{item.paymentId}</div> :
      <Link className="font-mono text-xs text-emerald-400 underline break-all" to={`/payments/${item.paymentId}`}>{item.paymentId}</Link>)}</>;
}
