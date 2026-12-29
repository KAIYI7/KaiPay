import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Link } from 'react-router-dom';
import { reconciliationApi } from '../../api/reconciliationApi';
import { useMerchant } from '../../context/MerchantContext';
import { reconciliationClasses, ReconciliationEvidence, ReconciliationFilter, ReconciliationObservation } from '../../models/reconciliation';
import { Card } from '../../components/common/Card';
import { OpenedArea } from '../../components/common/OpenedArea';
import { Button } from '../../components/common/Button';
import { useLanguage } from '../../i18n/language';
import { formatCentsToCurrency } from '../../utils/formatters';

const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const label = (value: string) => value.replace(/_/g, ' ');
function useDate() {
  const { formatDate } = useLanguage();
  return (value?: string) => value ? formatDate(value) : '—';
}

export function ReconciliationPage({ admin = false }: { admin?: boolean }) {
  const { activeMerchant } = useMerchant();
  const { t } = useLanguage();
  const [draft, setDraft] = useState('');
  const [scope, setScope] = useState('');
  const merchantId = admin ? scope : activeMerchant.id;
  return <div className="space-y-6">
    <div><h1 className="text-2xl font-semibold text-slate-100">{t.reconciliation.title}</h1>
      <p className="text-sm text-slate-400 mt-2">{t.reconciliation.subtitle}</p></div>
    <Card title={t.reconciliation.scope}><p className="text-sm text-slate-300">{t.reconciliation.scopeCompared}</p>
      <p className="text-sm text-slate-400 mt-2">{t.reconciliation.scopeCohort}</p>
      <p className="text-sm text-slate-400 mt-2">{t.reconciliation.scopeManual}</p>
    </Card>
    {admin && <Card title="Operator diagnostics"><form onSubmit={(event) => { event.preventDefault(); if (uuid.test(draft)) setScope(draft.toLowerCase()); }} className="flex flex-wrap gap-3 items-end">
      <label className="text-sm text-slate-300">Merchant UUID<input aria-label="Merchant UUID" value={draft} onChange={(event) => { setDraft(event.target.value); setScope(''); }}
        className="block bg-slate-900 border border-slate-700 rounded p-2 mt-1 w-80 max-w-full" spellCheck={false} /></label>
      <Button type="submit" variant="outline" disabled={!uuid.test(draft)}>View reports</Button>
    </form></Card>}
    {merchantId ? <ScopedReports key={`${admin ? 'admin' : 'merchant'}:${merchantId}`} merchantId={merchantId} admin={admin} /> :
      <p className="text-slate-400">{admin ? 'Enter one merchant UUID to view its stored reports.' : t.reconciliation.noMembership}</p>}
  </div>;
}
function ScopedReports({ merchantId, admin }: { merchantId: string; admin: boolean }) {
  const { t } = useLanguage();
  const date = useDate();
  const [page, setPage] = useState(0);
  const [selected, setSelected] = useState<{ id: string } | null>(null);
  const role = admin ? 'admin' : 'merchant';
  const runs = useQuery({ queryKey: ['reconciliation', role, merchantId, 'runs', page],
    queryFn: ({ signal }) => reconciliationApi.runs(merchantId, admin, page, signal), refetchOnWindowFocus: false, refetchOnReconnect: false });
  return <>
    <Card title={t.reconciliation.reports}>
      {runs.isError ? <p role="alert" className="text-rose-300">{t.reconciliation.failed}</p> : runs.isPending ?
        <p role="status">{t.reconciliation.loading}</p> : <>
          {!runs.data.content.length && <p className="text-slate-400">{t.reconciliation.none}</p>}
          <div className="data-scroll" tabIndex={0} role="region" aria-label={t.reconciliation.table}><table className="w-full text-left text-sm"><thead className="text-slate-400"><tr>
            <th className="py-2 pr-4">{t.reconciliation.run}</th><th className="pr-4">{t.reconciliation.cohort}</th><th className="pr-4">{t.reconciliation.coverage}</th><th>{t.reconciliation.report}</th></tr></thead>
            <tbody>{runs.data.content.map((run) => <tr key={run.runId} className="border-t border-slate-700 text-slate-300 align-top">
              <td className="py-3 pr-4"><div className="font-mono break-all">{run.runId}</div><div>{date(run.snapshotObservedAt)}</div></td>
              <td className="py-3 pr-4">{t.reconciliation.from(date(run.fromInclusive))}<br />{t.reconciliation.until(date(run.cutoffExclusive))}</td>
              <td className="py-3 pr-4">{t.reconciliation.examined(run.cohortCount)}<br />{t.reconciliation.matches(run.counts.MATCHED || 0)}<br />{t.reconciliation.missing(run.counts.EVIDENCE_UNAVAILABLE || 0)}</td>
              <td className="py-3"><Button size="sm" variant="outline" onClick={() => setSelected({ id: run.runId })} aria-label={t.reconciliation.inspectRun(run.runId)}>{t.reconciliation.inspect}</Button></td>
            </tr>)}</tbody></table></div>
          <div className="flex flex-wrap items-center justify-between gap-3 mt-4 text-sm text-slate-400"><span>{t.reconciliation.total(runs.data.totalElements)} · {t.common.page(page + 1)}</span>
            <div className="flex gap-2"><Button size="sm" variant="outline" disabled={!page} onClick={() => { setPage(page - 1); setSelected(null); }}>{t.reconciliation.previous}</Button>
              <Button size="sm" variant="outline" disabled={runs.data.last || page >= 100} onClick={() => { setPage(page + 1); setSelected(null); }}>{t.reconciliation.next}</Button></div></div>
        </>}
    </Card>
    {selected && <OpenedArea key={selected.id} of={selected} loads label={t.reconciliation.detail}><ReportDetail merchantId={merchantId} admin={admin} runId={selected.id} close={() => setSelected(null)} /></OpenedArea>}
  </>;
}
function ReportDetail({ merchantId, admin, runId, close }: { merchantId: string; admin: boolean; runId: string; close: () => void }) {
  const { t, explanationText } = useLanguage();
  const date = useDate();
  const [page, setPage] = useState(0);
  const [filter, setFilter] = useState<ReconciliationFilter>('NON_MATCHED');
  const [selected, setSelected] = useState<ReconciliationObservation | null>(null);
  const role = admin ? 'admin' : 'merchant';
  const detail = useQuery({ queryKey: ['reconciliation', role, merchantId, 'detail', runId],
    queryFn: ({ signal }) => reconciliationApi.detail(merchantId, admin, runId, signal), staleTime: Infinity,
    refetchOnWindowFocus: false, refetchOnReconnect: false });
  const observations = useQuery({ queryKey: ['reconciliation', role, merchantId, 'observations', runId, filter, page],
    queryFn: ({ signal }) => reconciliationApi.observations(merchantId, admin, runId, page, filter, signal), staleTime: Infinity,
    refetchOnWindowFocus: false, refetchOnReconnect: false });
  return <Card title={t.reconciliation.detail} action={<Button size="sm" variant="ghost" onClick={close}>{t.reconciliation.closeReport}</Button>}>
    {detail.isError ? <p role="alert" className="text-rose-300">{t.reconciliation.detailFailed}</p> : detail.isPending ? <p role="status">{t.reconciliation.detailLoading}</p> : <>
      <p className="text-sm text-slate-300">{detail.data.ruleset} · {detail.data.status} · {t.reconciliation.paymentsExamined(detail.data.cohortCount)}</p>
      <p className="text-sm text-slate-400 mt-2">{t.reconciliation.observed(date(detail.data.snapshotObservedAt), date(detail.data.completedAt))}</p>
      <p className="text-sm text-slate-400 mt-2">{t.reconciliation.limits(detail.data.paymentLimit, detail.data.graceSeconds, detail.data.executionLimitSeconds)}</p>
      {!detail.data.cohortCount && <p className="text-amber-300 mt-2">{t.reconciliation.noRecords}</p>}
      <dl aria-label={t.reconciliation.classes} className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-3 gap-3 my-5">
        {reconciliationClasses.filter((type) => detail.data.counts[type] > 0).map((type) => <div key={type} className="rounded-lg border border-slate-600 bg-slate-900 p-3">
          <dt className="text-sm text-slate-300">{label(type)}</dt><dd className="mt-1 text-2xl font-semibold tabular-nums text-slate-100">{detail.data.counts[type]}</dd>
        </div>)}
      </dl>
      <details className="mb-5 text-sm text-slate-400"><summary>{t.reconciliation.allClasses(reconciliationClasses.length)}</summary>
        <dl className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-3 gap-x-5 gap-y-3 mt-3">{reconciliationClasses.map((type) => <div key={type} className="flex justify-between gap-3"><dt>{label(type)}</dt><dd className="font-semibold tabular-nums text-slate-200">{detail.data.counts[type] || 0}</dd></div>)}</dl>
      </details>
    </>}
    <label className="block text-sm text-slate-300">{t.reconciliation.filter}<select value={filter} onChange={(event) => { setFilter(event.target.value as ReconciliationFilter); setPage(0); setSelected(null); }}
      className="block mt-2 w-full sm:w-auto max-w-full bg-slate-900 border border-slate-700 rounded-lg p-2.5"><option value="NON_MATCHED">{t.reconciliation.nonMatched}</option><option value="">{t.reconciliation.all}</option>
      {reconciliationClasses.map((type) => <option key={type} value={type}>{label(type)}</option>)}</select></label>
    {observations.isError ? <p role="alert" className="text-rose-300 mt-4">{t.reconciliation.observationsFailed}</p> : observations.isPending ? <p role="status" className="mt-4">{t.reconciliation.observationsLoading}</p> : <>
      {!observations.data.content.length && <p className="text-slate-400 mt-4">{t.reconciliation.noObservations}</p>}
      <ul className="mt-4 divide-y divide-slate-700">{observations.data.content.map((observation) => <li key={observation.paymentId} className="py-4 text-sm text-slate-300">
        <div className="flex flex-wrap items-center justify-between gap-3"><div>{!admin ? <Link className="text-emerald-400 underline break-all" to={`/payments/${observation.paymentId}`}>{observation.paymentId}</Link> : <span className="font-mono break-all">{observation.paymentId}</span>}
          <div>{label(observation.primaryClass)} · {observation.severity}</div></div><Button variant="outline" size="sm" onClick={() => setSelected({ ...observation })} aria-label={t.reconciliation.evidenceFor(observation.paymentId)}>{t.reconciliation.evidence}</Button></div>
        <p className="mt-2">{explanationText(observation)}</p>
      </li>)}</ul>
      <div className="flex flex-wrap items-center justify-between gap-3 mt-4 text-sm text-slate-400"><span>{t.reconciliation.observations(observations.data.totalElements)} · {t.common.page(page + 1)}</span><div className="flex gap-2">
        <Button size="sm" variant="outline" disabled={!page} onClick={() => { setPage(page - 1); setSelected(null); }}>{t.reconciliation.previousObservations}</Button>
        <Button size="sm" variant="outline" disabled={observations.data.last || page >= 100} onClick={() => { setPage(page + 1); setSelected(null); }}>{t.reconciliation.nextObservations}</Button></div></div>
    </>}
    {selected && <OpenedArea key={selected.paymentId} of={selected} label={t.reconciliation.observedEvidence}><div className="mt-5 border-t border-slate-700 pt-4"><div className="flex justify-between gap-2"><h3 className="font-semibold">{t.reconciliation.observedEvidence}</h3>
      <Button size="sm" variant="ghost" onClick={() => setSelected(null)}>{t.reconciliation.closeEvidence}</Button></div><Evidence evidence={selected.evidence} />
      <p className="text-xs text-slate-400 mt-3">{t.reconciliation.reasons(selected.reasonCodes.join(', ') || t.reconciliation.noReasons)}</p></div></OpenedArea>}
  </Card>;
}
function Evidence({ evidence: e }: { evidence: ReconciliationEvidence }) {
  const { t } = useLanguage();
  const date = useDate();
  const amount = (value?: number, currency?: string) => {
    if (value === undefined || !Number.isSafeInteger(value) || !currency || !/^[A-Z]{3}$/.test(currency)) return t.common.unavailable;
    return currency === 'MYR' ? t.reconciliation.ringgit(formatCentsToCurrency(value, currency), value) : t.reconciliation.minorUnits(currency, value);
  };
  const bool = (value?: boolean) => value === undefined ? t.reconciliation.notAssessed : value ? t.reconciliation.yes : t.reconciliation.no;
  return <dl className="grid grid-cols-1 md:grid-cols-2 gap-4 mt-3 text-sm text-slate-300">
    <div className="bg-slate-900 border border-slate-700 rounded-lg p-4"><dt className="text-slate-400">{t.reconciliation.paymentAmount}</dt><dd className="text-lg font-semibold tabular-nums text-slate-100 mt-2">{amount(e.paymentAmountCents, e.paymentCurrency)}</dd><dd className="mt-1">{t.reconciliation.version(e.paymentStatus || t.common.unavailable, String(e.paymentVersion ?? '—'))}</dd></div>
    {e.merchantMatches && e.operationPresent && <div className="bg-slate-900 border border-slate-700 rounded-lg p-4"><dt className="text-slate-400">{t.reconciliation.simulatorOutcome}</dt><dd className="text-lg font-semibold tabular-nums text-slate-100 mt-2">{amount(e.operationAmountCents, e.operationCurrency)}</dd><dd className="mt-1">{t.reconciliation.evaluations(e.disposition || t.common.unavailable, e.evaluationCount ?? 0)}</dd></div>}
    <div><dt className="text-slate-400">{t.reconciliation.binding}</dt><dd>{bool(e.operationPresent)} / {bool(e.merchantMatches)}</dd></div>
    {e.merchantMatches && e.operationPresent && <div><dt className="text-slate-400">{t.reconciliation.resultFields}</dt><dd>{date(e.resultAt)}</dd><dd>{t.reconciliation.fields(bool(e.referenceMatches), bool(e.codeMatches), bool(e.messageMatches))}</dd></div>}
    <div><dt className="text-slate-400">{t.reconciliation.eventIds}</dt><dd className="break-all">{e.eventIds?.join(', ') || t.common.unavailable}</dd></div>
    <div><dt className="text-slate-400">{t.reconciliation.context}</dt><dd>{e.contextIncomplete ? t.reconciliation.contextIncomplete : t.reconciliation.contextBounded}</dd></div>
  </dl>;
}
