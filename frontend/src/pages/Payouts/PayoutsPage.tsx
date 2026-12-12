import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from 'react-router-dom';
import { payoutApi } from '../../api/payoutApi';
import { useMerchant } from '../../context/MerchantContext';
import { PayoutItem, PayoutStatus } from '../../models/payout';
import { Badge } from '../../components/common/Badge';
import { Button } from '../../components/common/Button';
import { Card } from '../../components/common/Card';
import { formatCentsToCurrency, formatDate } from '../../utils/formatters';

const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const statuses: Record<PayoutStatus, { variant: 'info' | 'success' | 'danger'; meaning: string }> = {
  PENDING: { variant: 'info', meaning: 'In transit: out of the balance, simulated transfer not complete.' },
  PAID: { variant: 'success', meaning: 'The simulated transfer is complete.' },
  FAILED: { variant: 'danger', meaning: 'The amount went back to the balance for a later payout.' },
};

export function PayoutsPage({ admin = false }: { admin?: boolean }) {
  const { activeMerchant } = useMerchant();
  const [draft, setDraft] = useState('');
  const [scope, setScope] = useState('');
  const merchantId = admin ? scope : activeMerchant.id;
  return <div className="space-y-6">
    <div><h1 className="text-2xl font-semibold text-slate-100">Payouts</h1>
      <p className="text-sm text-slate-400 mt-2">Simulated payouts of the merchant balance. No bank transfer and no real money.</p></div>
    <Card title="How payouts work"><p className="text-sm text-slate-300">Each payout pays the captures, refunds and returned payouts posted before its cutoff that no earlier payout included.</p>
      <p className="text-sm text-slate-400 mt-2">A zero or negative total creates no payout; it carries forward into the next one. An operator runs payouts from the command line, and this page only displays them. Times use your browser's time zone.</p></Card>
    {admin && <Card title="Operator diagnostics"><form onSubmit={(event) => { event.preventDefault(); if (uuid.test(draft)) setScope(draft.toLowerCase()); }} className="flex flex-wrap gap-3 items-end">
      <label className="text-sm text-slate-300">Merchant UUID<input aria-label="Merchant UUID" value={draft} onChange={(event) => { setDraft(event.target.value); setScope(''); }}
        className="block bg-slate-900 border border-slate-700 rounded p-2 mt-1 w-80 max-w-full" spellCheck={false} /></label>
      <Button type="submit" variant="outline" disabled={!uuid.test(draft)}>View payouts</Button>
    </form></Card>}
    {merchantId ? <ScopedPayouts key={`${admin ? 'admin' : 'merchant'}:${merchantId}`} merchantId={merchantId} admin={admin} /> :
      <p className="text-slate-400">{admin ? 'Enter one merchant UUID to view its payouts.' : 'No merchant membership is assigned.'}</p>}
  </div>;
}

function StatusBadge({ status }: { status: PayoutStatus }) {
  return <Badge variant={statuses[status]?.variant}>{status}</Badge>;
}

function Pager({ noun, total, page, last, setPage }: { noun: string; total: number; page: number; last: boolean; setPage: (page: number) => void }) {
  return <div className="flex flex-wrap items-center justify-between gap-3 mt-4 text-sm text-slate-400"><span>{total} {total === 1 ? noun.slice(0, -1) : noun} · Page {page + 1}</span>
    <div className="flex gap-2"><Button size="sm" variant="outline" disabled={!page} onClick={() => setPage(page - 1)}>Previous {noun}</Button>
      <Button size="sm" variant="outline" disabled={last || page >= 100} onClick={() => setPage(page + 1)}>Next {noun}</Button></div></div>;
}

function ScopedPayouts({ merchantId, admin }: { merchantId: string; admin: boolean }) {
  const [page, setPage] = useState(0);
  const [selected, setSelected] = useState<string | null>(null);
  const queryClient = useQueryClient();
  const scope = ['payouts', admin ? 'admin' : 'merchant', merchantId];
  // Refresh the open statement with the list, or the two could show different statuses. Payout lines never change.
  const refresh = () => Promise.all(['list', 'detail'].map((part) => queryClient.invalidateQueries({ queryKey: [...scope, part] })));
  const payouts = useQuery({ queryKey: [...scope, 'list', page],
    queryFn: ({ signal }) => payoutApi.list(merchantId, admin, page, signal) });
  return <>
    <Card title="Payout history" action={<Button size="sm" variant="outline" disabled={payouts.isFetching} onClick={refresh}>Refresh</Button>}>
      {payouts.isError ? <p role="alert" className="text-rose-300">Payouts could not be loaded.</p> : payouts.isPending ?
        <p role="status">Loading payouts…</p> : <>
          {!payouts.data.content.length ? <p className="text-slate-400">No payouts yet.</p> :
            <div className="data-scroll" tabIndex={0} role="region" aria-label="Payouts table"><table className="w-full text-left text-sm"><thead className="text-slate-400"><tr>
              <th className="py-2 pr-4">Cutoff</th><th className="pr-4 text-right">Amount</th><th className="pr-4">Status</th><th className="pr-4">Items</th><th className="pr-4">Completed</th><th>Statement</th></tr></thead>
              <tbody>{payouts.data.content.map((payout) => <tr key={payout.payoutId} className="border-t border-slate-700 text-slate-300">
                <td className="py-3 pr-4 whitespace-nowrap">{formatDate(payout.cutoffExclusive)}</td>
                <td className="py-3 pr-4 text-right font-semibold tabular-nums whitespace-nowrap text-slate-100">{formatCentsToCurrency(payout.amountCents, payout.currency)}</td>
                <td className="py-3 pr-4"><StatusBadge status={payout.status} /></td>
                <td className="py-3 pr-4 tabular-nums">{payout.itemCount}</td>
                <td className="py-3 pr-4 whitespace-nowrap">{formatDate(payout.completedAt || '')}</td>
                <td className="py-3"><Button size="sm" variant="outline" onClick={() => setSelected(payout.payoutId)} aria-label={`View payout ${payout.payoutId}`}>View</Button></td>
              </tr>)}</tbody></table></div>}
          <Pager noun="payouts" total={payouts.data.totalElements} page={page} last={payouts.data.last} setPage={(next) => { setPage(next); setSelected(null); }} />
        </>}
    </Card>
    {selected && <PayoutStatement key={selected} merchantId={merchantId} admin={admin} payoutId={selected} close={() => setSelected(null)} />}
  </>;
}

function PayoutStatement({ merchantId, admin, payoutId, close }: { merchantId: string; admin: boolean; payoutId: string; close: () => void }) {
  const [page, setPage] = useState(0);
  const scope = ['payouts', admin ? 'admin' : 'merchant', merchantId];
  const detail = useQuery({ queryKey: [...scope, 'detail', payoutId], queryFn: ({ signal }) => payoutApi.detail(merchantId, admin, payoutId, signal), staleTime: 0 });
  // The lines of a payout never change after it is created; only its status does.
  const items = useQuery({ queryKey: [...scope, 'items', payoutId, page], queryFn: ({ signal }) => payoutApi.items(merchantId, admin, payoutId, page, signal), staleTime: Infinity });
  return <Card title="Payout statement" action={<Button size="sm" variant="ghost" onClick={close}>Close statement</Button>}>
    {detail.isError ? <p role="alert" className="text-rose-300">Payout details could not be loaded.</p> : detail.isPending ? <p role="status">Loading payout…</p> : <>
      <div className="flex flex-wrap items-center gap-3"><span className="text-2xl font-semibold tabular-nums text-slate-100">{formatCentsToCurrency(detail.data.amountCents, detail.data.currency)}</span>
        <StatusBadge status={detail.data.status} /></div>
      <p className="text-sm text-slate-300 mt-2">{statuses[detail.data.status]?.meaning}</p>
      <dl className="grid grid-cols-1 sm:grid-cols-2 gap-3 mt-4 text-sm text-slate-300">
        <div><dt className="text-slate-400">Payout ID</dt><dd className="font-mono break-all">{detail.data.payoutId}</dd></div>
        <div><dt className="text-slate-400">Activity posted before</dt><dd>{formatDate(detail.data.cutoffExclusive)}</dd></div>
        <div><dt className="text-slate-400">Created</dt><dd>{formatDate(detail.data.createdAt)}</dd></div>
        <div><dt className="text-slate-400">Completed</dt><dd>{formatDate(detail.data.completedAt || '')}</dd></div>
      </dl></>}
    {items.isError ? <p role="alert" className="text-rose-300 mt-4">Payout items could not be loaded.</p> : items.isPending ? <p role="status" className="mt-4">Loading items…</p> : <>
      <div className="data-scroll mt-5" tabIndex={0} role="region" aria-label="Payout items table"><table className="w-full text-left text-sm"><thead className="text-slate-400"><tr>
        <th className="py-2 pr-4">Item</th><th className="pr-4">Posted</th><th className="text-right">Net amount</th></tr></thead>
        <tbody>{items.data.content.map((item) => <tr key={item.journalId} className="border-t border-slate-700 text-slate-300 align-top">
          <td className="py-3 pr-4"><ItemSource item={item} admin={admin} /></td>
          <td className="py-3 pr-4 whitespace-nowrap">{formatDate(item.postedAt)}</td>
          <td className={`py-3 text-right font-semibold tabular-nums whitespace-nowrap ${item.amountCents < 0 ? 'text-purple-300' : 'text-slate-100'}`}>{formatCentsToCurrency(item.amountCents, item.currency)}</td>
        </tr>)}</tbody></table></div>
      <p className="text-xs text-slate-400 mt-3">Amounts are the merchant share after platform fees. All lines together add up to the payout.</p>
      <Pager noun="items" total={items.data.totalElements} page={page} last={items.data.last} setPage={setPage} />
    </>}
  </Card>;
}

/** A refund links to its payment, where refunds are listed. Operators have no merchant payment page to open. */
function ItemSource({ item, admin }: { item: PayoutItem; admin: boolean }) {
  if (item.sourceType === 'SETTLEMENT') {
    return <><div>Returned from a failed payout</div><div className="font-mono text-xs text-slate-400 break-all">{item.returnedPayoutId}</div></>;
  }
  return <><div>{item.sourceType === 'PAYMENT_REFUND' ? 'Refund of payment' : 'Captured payment'}</div>
    {item.paymentId && (admin ? <div className="font-mono text-xs text-slate-400 break-all">{item.paymentId}</div> :
      <Link className="font-mono text-xs text-emerald-400 underline break-all" to={`/payments/${item.paymentId}`}>{item.paymentId}</Link>)}</>;
}
