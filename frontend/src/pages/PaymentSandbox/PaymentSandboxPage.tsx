import React, { useState } from 'react';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { paymentsApi } from '../../api/paymentsApi';
import { DEV_MERCHANTS } from '../../config/devMerchants';
import { useMerchant } from '../../context/MerchantContext';
import { Payment } from '../../models/payment';
import { ApiError } from '../../models/api';
import { Card } from '../../components/common/Card';
import { Button } from '../../components/common/Button';
import { Input } from '../../components/common/Input';
import { Select } from '../../components/common/Select';
import { IdempotencyConflictBanner } from '../../components/payment/IdempotencyConflictBanner';
import { Spinner } from '../../components/common/Spinner';
import { useLanguage } from '../../i18n/language';
import { generateIdempotencyKey, parseMyrToSen } from '../../utils/formatters';
import { FlaskConical, Send, RefreshCw, AlertTriangle, CheckCircle2, ArrowRight } from 'lucide-react';
import { Link } from 'react-router-dom';

export const PaymentSandboxPage: React.FC = () => {
  const { activeMerchant } = useMerchant();
  const { t, errorText, fieldText } = useLanguage();
  const queryClient = useQueryClient();
  // Synthetic choices are hints for known seed data, never authorization.
  const customers = DEV_MERCHANTS.find((merchant) => merchant.id === activeMerchant.id)?.defaultCustomers || [];

  // Form State
  const [ringgit, setRinggit] = useState<string>('50.00');
  const [amountInvalid, setAmountInvalid] = useState(false);
  const [customerId, setCustomerId] = useState<string>(
    customers[0]?.id || ''
  );
  const [orderId, setOrderId] = useState<string>('ORD-' + Math.floor(10000 + Math.random() * 90000));
  const [idempotencyKey, setIdempotencyKey] = useState<string>(() => generateIdempotencyKey());

  // Result state
  const [lastPayment, setLastPayment] = useState<Payment | null>(null);
  const [idempotencyMode, setIdempotencyMode] = useState<'initial' | 'replay' | 'conflict' | null>(null);
  const [lastError, setLastError] = useState<ApiError | null>(null);

  const createPaymentMutation = useMutation({
    mutationFn: async (params: { key: string; amountCents: number; custId: string; order: string }) => {
      return paymentsApi.createPayment(params.key, {
        amountCents: params.amountCents,
        currency: 'MYR',
        customerId: params.custId,
        metadata: { orderId: params.order },
      }, activeMerchant.id);
    },
    onSuccess: (payment, variables) => {
      setLastError(null);
      // Check if it's a replay of existing payment
      if (lastPayment && lastPayment.idempotencyKey === variables.key && lastPayment.id === payment.id) {
        setIdempotencyMode('replay');
      } else {
        setIdempotencyMode('initial');
      }
      setLastPayment(payment);
      queryClient.invalidateQueries({ queryKey: ['payments', activeMerchant.id] });
    },
    onError: (err: ApiError) => {
      if (err.status === 409) {
        setIdempotencyMode('conflict');
      } else {
        setIdempotencyMode(null);
      }
      setLastError(err);
    },
  });

  const submitPayment = (amountDelta = 0) => {
    const amountCents = parseMyrToSen(ringgit);
    if (amountCents === null || !Number.isSafeInteger(amountCents + amountDelta)) {
      setAmountInvalid(true);
      return;
    }
    setAmountInvalid(false);
    createPaymentMutation.mutate({
      key: idempotencyKey,
      amountCents: amountCents + amountDelta,
      custId: customerId,
      order: orderId,
    });
  };

  const handleStandardSubmit = (e: React.FormEvent) => {
    e.preventDefault();
    submitPayment();
  };

  const handleTestIdempotentReplay = () => submitPayment();

  // Same key, with RM25.00 added to demonstrate a payload conflict.
  const handleTestConflictMismatch = () => submitPayment(2500);

  const handleGenerateNewKey = () => {
    setIdempotencyKey(generateIdempotencyKey());
    setOrderId('ORD-' + Math.floor(10000 + Math.random() * 90000));
    setIdempotencyMode(null);
    setLastError(null);
  };

  const customerOptions = customers.map((c) => ({
    value: c.id,
    label: `${c.name} (${c.email})`,
  }));

  return (
    <div className="space-y-6">
      {/* Header */}
      <div>
        <div className="flex items-center gap-2 text-xs font-semibold text-emerald-400 uppercase tracking-wider">
          <FlaskConical className="w-4 h-4" />
          {t.sandbox.kicker}
        </div>
        <h1 className="text-2xl font-bold text-slate-100 tracking-tight mt-1">
          {t.sandbox.title}
        </h1>
        <p className="text-sm text-slate-400 mt-1">
          {t.sandbox.intro}
        </p>
      </div>

      <div className="grid grid-cols-1 lg:grid-cols-12 gap-6">
        {/* Left Column: Interactive Form & 1-Click Test Actions */}
        <div className="lg:col-span-7 space-y-6">
          <Card title={t.sandbox.parameters} subtitle={t.sandbox.parametersHelp}>
            <form onSubmit={handleStandardSubmit} className="space-y-4">
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
                <Input
                  label={t.sandbox.amount}
                  type="number"
                  step="0.01"
                  min="0.01"
                  value={ringgit}
                  onChange={(e) => setRinggit(e.target.value)}
                  error={amountInvalid ? t.sandbox.amountInvalid : undefined}
                  helperText={parseMyrToSen(ringgit) === null ? t.sandbox.senRule : t.sandbox.sen(parseMyrToSen(ringgit)!)}
                  required
                />

                <Input label={t.sandbox.currency} value={t.sandbox.ringgit} readOnly />
              </div>

              {customers.length > 0 ? <Select label={t.sandbox.customer} options={customerOptions} value={customerId} onChange={(e) => setCustomerId(e.target.value)} helperText={t.sandbox.customerHelp} /> :
                <Input label={t.sandbox.customerId} value={customerId} onChange={(e) => setCustomerId(e.target.value)} required helperText={t.sandbox.customerIdHelp} />}

              <Input
                label={t.sandbox.order}
                value={orderId}
                onChange={(e) => setOrderId(e.target.value)}
                helperText={t.sandbox.orderHelp}
              />

              <div>
                <div className="flex items-center justify-between mb-1.5">
                  <label className="block text-xs font-medium text-slate-300">
                    {t.sandbox.key}
                  </label>
                  <button
                    type="button"
                    onClick={handleGenerateNewKey}
                    className="text-[11px] text-emerald-400 hover:text-emerald-300 flex items-center gap-1"
                  >
                    <RefreshCw className="w-3 h-3" />
                    {t.sandbox.newKey}
                  </button>
                </div>
                <input
                  type="text"
                  value={idempotencyKey}
                  onChange={(e) => setIdempotencyKey(e.target.value)}
                  className="w-full bg-slate-900 border border-slate-700 rounded-lg px-3.5 py-2 text-xs font-mono text-slate-200 focus:outline-none focus:ring-2 focus:ring-emerald-500"
                  required
                />
              </div>

              <div className="pt-2 flex flex-col sm:flex-row gap-3">
                <Button
                  type="submit"
                  variant="primary"
                  isLoading={createPaymentMutation.isPending}
                  className="gap-2 flex-1"
                >
                  <Send className="w-4 h-4" />
                  {t.sandbox.submit}
                </Button>

                <Button
                  type="button"
                  variant="outline"
                  onClick={handleGenerateNewKey}
                  className="text-xs"
                >
                  {t.sandbox.reset}
                </Button>
              </div>
            </form>
          </Card>

          {/* Quick Idempotency Test Harness Buttons */}
          <Card
            title={t.sandbox.scenarios}
            subtitle={t.sandbox.scenariosHelp}
          >
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
              <Button
                type="button"
                variant="secondary"
                size="sm"
                onClick={handleTestIdempotentReplay}
                disabled={createPaymentMutation.isPending}
                className="gap-2 justify-start text-left h-auto py-2.5"
              >
                <RefreshCw className="w-4 h-4 text-sky-400 shrink-0" />
                <div>
                  <div className="font-semibold text-xs text-sky-300">{t.sandbox.replay}</div>
                  <div className="text-[10px] text-slate-400 font-normal">
                    {t.sandbox.replayHelp}
                  </div>
                </div>
              </Button>

              <Button
                type="button"
                variant="secondary"
                size="sm"
                onClick={handleTestConflictMismatch}
                disabled={createPaymentMutation.isPending}
                className="gap-2 justify-start text-left h-auto py-2.5 border border-amber-500/30"
              >
                <AlertTriangle className="w-4 h-4 text-amber-400 shrink-0" />
                <div>
                  <div className="font-semibold text-xs text-amber-300">{t.sandbox.conflict}</div>
                  <div className="text-[10px] text-slate-400 font-normal">
                    {t.sandbox.conflictHelp}
                  </div>
                </div>
              </Button>
            </div>
          </Card>
        </div>

        {/* Right Column: Live Backend Response Visualizer */}
        <div className="lg:col-span-5 space-y-6">
          {/* Status Alert Banners */}
          {idempotencyMode === 'replay' && lastPayment && (
            <IdempotencyConflictBanner
              type="replay"
              message={t.sandbox.replayed(idempotencyKey)}
              idempotencyKey={idempotencyKey}
            />
          )}

          {idempotencyMode === 'conflict' && lastError && (
            <IdempotencyConflictBanner
              type="conflict"
              message={errorText(lastError)}
              idempotencyKey={idempotencyKey}
            />
          )}

          {idempotencyMode === 'initial' && lastPayment && (
            <div className="rounded-xl border border-emerald-500/40 bg-emerald-950/20 p-4 text-emerald-200 flex items-start gap-3">
              <CheckCircle2 className="w-5 h-5 text-emerald-400 shrink-0 mt-0.5" />
              <div>
                <h4 className="text-sm font-semibold text-emerald-300">
                  {t.sandbox.created}
                </h4>
                <p className="text-xs text-emerald-200/80 mt-1">
                  {t.sandbox.createdHelp(<code className="font-mono font-bold">CREATED</code>)}
                </p>
              </div>
            </div>
          )}

          {lastError && lastError.status !== 409 && (
            <div className="rounded-xl border border-rose-500/40 bg-rose-950/30 p-4 text-rose-200 flex items-start gap-3">
              <AlertTriangle className="w-5 h-5 text-rose-400 shrink-0 mt-0.5" />
              <div>
                <h4 className="text-sm font-semibold text-rose-300">
                  HTTP {lastError.status} {lastError.errorName}
                </h4>
                <p className="text-xs text-rose-200/90 mt-1">{errorText(lastError)}</p>
                {lastError.validationErrors && (
                  <ul className="text-xs mt-2 list-disc list-inside space-y-0.5 text-rose-300">
                    {lastError.validationErrors.map((v, i) => (
                      <li key={i}>
                        <span className="font-semibold font-mono">{v.field}:</span> {fieldText(v)}
                      </li>
                    ))}
                  </ul>
                )}
              </div>
            </div>
          )}

          {/* Response Payload Inspector */}
          <Card
            title={t.sandbox.response}
            subtitle={t.sandbox.responseHelp}
            action={
              lastPayment && (
                <Link to={`/payments/${lastPayment.id}`}>
                  <Button variant="ghost" size="sm" className="text-xs gap-1 text-emerald-400">
                    <span>{t.sandbox.inspect}</span>
                    <ArrowRight className="w-3.5 h-3.5" />
                  </Button>
                </Link>
              )
            }
          >
            {createPaymentMutation.isPending && (
              <div className="py-16 flex flex-col items-center justify-center gap-2">
                <Spinner />
                <span className="text-xs text-slate-400">{t.sandbox.executing}</span>
              </div>
            )}

            {!createPaymentMutation.isPending && lastPayment && (
              <pre className="bg-slate-950 p-4 rounded-lg font-mono text-xs text-emerald-300 overflow-x-auto border border-slate-800">
                {JSON.stringify(lastPayment, null, 2)}
              </pre>
            )}

            {!createPaymentMutation.isPending && !lastPayment && !lastError && (
              <div className="py-16 text-center text-xs text-slate-500">
                {t.sandbox.empty}
              </div>
            )}

            {!createPaymentMutation.isPending && lastError && (
              <pre className="bg-slate-950 p-4 rounded-lg font-mono text-xs text-rose-300 overflow-x-auto border border-slate-800">
                {JSON.stringify(
                  {
                    status: lastError.status,
                    error: lastError.errorName,
                    code: lastError.code,
                    message: lastError.message,
                    path: lastError.path,
                    validationErrors: lastError.validationErrors,
                  },
                  null,
                  2
                )}
              </pre>
            )}
          </Card>
        </div>
      </div>
    </div>
  );
};
