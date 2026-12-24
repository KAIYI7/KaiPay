import React, { useEffect, useRef, useState } from 'react';
import { useParams, Link } from 'react-router-dom';
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { paymentsApi } from '../../api/paymentsApi';
import { refundApi } from '../../api/refundApi';
import { webhookApi } from '../../api/webhookApi';
import { isIntegrationPayment } from '../../utils/integration';
import { DEMO_POLLING_MS, isDemo } from '../../config/demo';
import { en } from '../../i18n/en';
import { useMerchant } from '../../context/MerchantContext';
import { RefundStatus } from '../../models/refund';
import { Card } from '../../components/common/Card';
import { Modal } from '../../components/common/Modal';
import { Button } from '../../components/common/Button';
import { Input } from '../../components/common/Input';
import { Select } from '../../components/common/Select';
import { Badge } from '../../components/common/Badge';
import { PaymentStatusBadge } from '../../components/payment/PaymentStatusBadge';
import { StateMachineStepper } from '../../components/payment/StateMachineStepper';
import { CopyButton } from '../../components/common/CopyButton';
import { Spinner } from '../../components/common/Spinner';
import { useLanguage } from '../../i18n/language';
import { formatCentsToCurrency, generateIdempotencyKey, parseMyrToSen, truncateId } from '../../utils/formatters';
import {
  ArrowLeft,
  CreditCard,
  Key,
  Shield,
  FileJson,
  Radio,
  AlertOctagon,
  RotateCw,
  CheckCircle2,
  RotateCcw,
  Coins,
  X,
  Scale,
  AlertTriangle,
} from 'lucide-react';

/** Worded only when it is shown, so that it follows a change of language. */
interface Message { text: (language: ReturnType<typeof useLanguage>) => string }

const demoReasons = ['returned', 'cancelled', 'duplicate'] as const;

export const PaymentDetailsPage: React.FC = () => {
  const { id } = useParams<{ id: string }>();
  const { activeMerchant } = useMerchant();

  // A new view lifetime resets every form, modal and action result on a context switch.
  return <MerchantPaymentDetails key={JSON.stringify([activeMerchant.id, id])} merchantId={activeMerchant.id} id={id} />;
};

interface PaymentAction {
  merchantId: string;
  paymentId: string;
  key: string;
}

const MerchantPaymentDetails: React.FC<{ merchantId: string; id?: string }> = ({ merchantId, id }) => {
  const language = useLanguage();
  const { t, formatDate, errorText, failureText } = language;
  const queryClient = useQueryClient();
  const isCurrentView = useRef(true);
  useEffect(() => {
    isCurrentView.current = true;
    return () => { isCurrentView.current = false; };
  }, []);

  const invalidateActionQueries = ({ merchantId: originMerchant, paymentId }: PaymentAction) => {
    // Completion still refreshes the originating merchant's cache after the view unmounts.
    for (const queryKey of [
      ['payment', originMerchant, paymentId],
      ['payment-refunds', originMerchant, paymentId],
      ['payments', originMerchant],
      ['ledger-balance', originMerchant],
      ['ledger-journals', originMerchant],
      ['ledger-journals-summary', originMerchant],
    ]) {
      void queryClient.invalidateQueries({ queryKey });
    }
  };

  // Modals & Action States
  const [isCaptureModalOpen, setIsCaptureModalOpen] = useState(false);
  const [isRefundModalOpen, setIsRefundModalOpen] = useState(false);
  const [captureIdempotencyKey, setCaptureIdempotencyKey] = useState('');
  const [refundIdempotencyKey, setRefundIdempotencyKey] = useState('');
  const [refundAmountMyr, setRefundAmountMyr] = useState('');
  const [refundReason, setRefundReason] = useState('');
  const [actionSuccessMessage, setActionSuccessMessage] = useState<Message | null>(null);
  const [actionErrorMessage, setActionErrorMessage] = useState<Message | null>(null);
  const [queryResult, setQueryResult] = useState<Message | null>(null);
  const [querying, setQuerying] = useState(false);

  // A payment without an answer from the bank would keep an abandoned demo sandbox in use.
  const [pollingStopped, setPollingStopped] = useState(false);
  useEffect(() => {
    if (!isDemo()) return;
    const timer = setTimeout(() => setPollingStopped(true), DEMO_POLLING_MS);
    return () => clearTimeout(timer);
  }, []);

  // 1. Fetch Payment
  const {
    data: payment,
    isLoading: isPaymentLoading,
    isError: isPaymentError,
    error: paymentError,
    refetch: refetchPayment,
  } = useQuery({
    queryKey: ['payment', merchantId, id],
    queryFn: () => paymentsApi.getPayment(id!, merchantId),
    enabled: !!id,
    refetchInterval: (query) => {
      const status = query.state.data?.status;
      return !pollingStopped && (status === 'CREATED' || status === 'PROCESSING') ? 1000 : false;
    },
  });

  const isInFlight = payment?.status === 'CREATED' || payment?.status === 'PROCESSING';

  // 3. Fetch Refunds History
  const {
    data: refunds = [],
    isLoading: isRefundsLoading,
    refetch: refetchRefunds,
  } = useQuery({
    queryKey: ['payment-refunds', merchantId, id],
    queryFn: () => refundApi.listPaymentRefunds(id!, merchantId),
    enabled: !!id,
  });

  // Webhook deliveries for this payment, as the server reports them.
  const deliveries = useQuery({
    queryKey: ['payment-deliveries', merchantId, id],
    queryFn: ({ signal }) => webhookApi.deliveries(merchantId, 0, undefined, signal, id!),
    enabled: !!id && !isDemo(),
  });

  // Query: re-read the payment, its refunds and its webhook deliveries.
  const handleQuery = async () => {
    setQuerying(true);
    const results = await Promise.all([refetchPayment(), refetchRefunds(), ...(isDemo() ? [] : [deliveries.refetch()])]);
    if (!isCurrentView.current) return;
    const failed = (['payment', 'refunds', 'deliveries'] as const).filter((_, index) => results[index]?.isError);
    const at = new Date();
    setQueryResult({ text: ({ t, t: { payment: texts }, formatTime }) => failed.length
      ? texts.queryFailed(formatTime(at), failed.map((part) => texts.queryParts[part]).join(texts.listSeparator))
      : isDemo() ? t.demo.queried(formatTime(at)) : texts.queried(formatTime(at)) });
    setQuerying(false);
  };

  // Calculate refund limits
  const hasMismatchedRefundCurrency = !!payment && refunds.some((r) => r.currency !== payment.currency);
  const totalRefundedCents = refunds
    .filter((r) => r.status === 'COMPLETED' && r.currency === payment?.currency)
    .reduce((sum, r) => sum + r.amountCents, 0);

  const remainingRefundableCents = payment
    ? Math.max(0, payment.amountCents - totalRefundedCents)
    : 0;

  // 4. Capture Mutation
  const captureMutation = useMutation({
    mutationFn: async ({ merchantId: originMerchant, paymentId, key }: PaymentAction) => {
      return paymentsApi.capturePayment(paymentId, key, originMerchant);
    },
    onSuccess: (updatedPayment, action) => {
      invalidateActionQueries(action);
      if (!isCurrentView.current) return;
      setIsCaptureModalOpen(false);
      setActionErrorMessage(null);
      const amount = formatCentsToCurrency(updatedPayment.amountCents, updatedPayment.currency);
      setActionSuccessMessage({ text: ({ t }) => t.payment.captureDone(updatedPayment.id, amount) });
    },
    onError: (err: Error) => {
      if (!isCurrentView.current) return;
      setActionErrorMessage({ text: ({ t, errorText }) => errorText(err, t.payment.captureFailed) });
    },
  });

  // 5. Refund Mutation
  const refundMutation = useMutation({
    mutationFn: async ({
      amountCents,
      reason,
      key,
      merchantId: originMerchant,
      paymentId,
    }: PaymentAction & {
      amountCents: number;
      reason?: string;
    }) => {
      return refundApi.createRefund(paymentId, { amountCents, reason }, key, originMerchant);
    },
    onSuccess: (refund, action) => {
      invalidateActionQueries(action);
      if (!isCurrentView.current) return;
      setIsRefundModalOpen(false);
      setActionErrorMessage(null);
      const amount = formatCentsToCurrency(refund.amountCents, refund.currency);
      setActionSuccessMessage({ text: ({ t }) => t.payment.refundDone(refund.id, amount, refund.status) });
      setRefundAmountMyr('');
      setRefundReason('');
    },
    onError: (err: Error) => {
      if (!isCurrentView.current) return;
      setActionErrorMessage({ text: ({ t, errorText }) => errorText(err, t.payment.refundFailed) });
    },
  });

  // Open Capture Modal Handler
  const handleOpenCaptureModal = () => {
    setCaptureIdempotencyKey(generateIdempotencyKey());
    setActionErrorMessage(null);
    setIsCaptureModalOpen(true);
  };

  // Open Refund Modal Handler
  const handleOpenRefundModal = () => {
    setRefundIdempotencyKey(generateIdempotencyKey());
    setRefundAmountMyr((remainingRefundableCents / 100).toFixed(2));
    setRefundReason('');
    setActionErrorMessage(null);
    setIsRefundModalOpen(true);
  };

  // Submit Capture
  const handleConfirmCapture = () => {
    captureMutation.mutate({ merchantId, paymentId: id!, key: captureIdempotencyKey });
  };

  // Submit Refund
  const handleConfirmRefund = (e: React.FormEvent) => {
    e.preventDefault();
    const amountCents = parseMyrToSen(refundAmountMyr);
    if (amountCents === null) {
      setActionErrorMessage({ text: ({ t }) => t.payment.refundInvalid });
      return;
    }
    if (amountCents > remainingRefundableCents) {
      const amount = formatCentsToCurrency(remainingRefundableCents, payment?.currency);
      setActionErrorMessage({ text: ({ t }) => t.payment.refundTooLarge(amount) });
      return;
    }

    refundMutation.mutate({
      merchantId,
      paymentId: id!,
      amountCents,
      reason: refundReason.trim() || undefined,
      key: refundIdempotencyKey,
    });
  };

  const getRefundStatusBadge = (status: RefundStatus) => {
    switch (status) {
      case 'COMPLETED':
        return (
          <Badge variant="success" className="font-mono text-xs">
            <CheckCircle2 className="w-3 h-3" />
            COMPLETED
          </Badge>
        );
      case 'PENDING':
        return (
          <Badge variant="warning" className="font-mono text-xs">
            <RotateCw className="w-3 h-3 animate-spin" />
            PENDING
          </Badge>
        );
      case 'FAILED':
        return (
          <Badge variant="danger" className="font-mono text-xs">
            <AlertOctagon className="w-3 h-3" />
            FAILED
          </Badge>
        );
      default:
        return <Badge className="font-mono text-xs">{status}</Badge>;
    }
  };

  if (isPaymentLoading) {
    return (
      <div className="py-24 flex justify-center">
        <Spinner size="lg" />
      </div>
    );
  }

  if (isPaymentError || !payment) {
    return (
      <div className="space-y-4">
        <Link to="/payments">
          <Button variant="outline" size="sm" className="gap-1.5 text-xs">
            <ArrowLeft className="w-4 h-4" />
            {t.payment.back}
          </Button>
        </Link>
        <Card className="p-8 text-center">
          <h3 className="text-base font-semibold text-rose-400">{t.payment.notFound}</h3>
          <p className="text-xs text-slate-400 mt-1">
            {errorText(paymentError, t.payment.notFoundHelp)}
          </p>
        </Card>
      </div>
    );
  }

  // A payment created through the integration API stays read only here: a capture or refund would
  // move it to a status the integration does not map.
  const integrationOwned = isIntegrationPayment(payment.idempotencyKey);
  const canCapture = !integrationOwned && payment.currency === 'MYR' && payment.status === 'AUTHORIZED';
  const canRefund = !integrationOwned && payment.currency === 'MYR' && !hasMismatchedRefundCurrency &&
    (payment.status === 'CAPTURED' || payment.status === 'PARTIALLY_REFUNDED') &&
    remainingRefundableCents > 0;

  return (
    <div className="space-y-6">
      {/* Navigation & Header */}
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-4">
        <div className="space-y-1">
          <Link to="/payments">
            <Button variant="ghost" size="sm" className="gap-1.5 text-xs -ml-2 mb-1 text-slate-400">
              <ArrowLeft className="w-3.5 h-3.5" />
              {t.payment.payments}
            </Button>
          </Link>
          <div className="flex items-center gap-3">
            <div className="min-w-0"><h1 className="text-2xl font-bold text-slate-100">{t.payment.title}</h1><p className="text-sm font-mono text-slate-300 break-all mt-1">{payment.id}</p></div>
            <CopyButton text={payment.id} />
          </div>
          <p className="text-xs text-slate-400">
            {t.payment.created(formatDate(payment.createdAt), payment.version)}
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-3">
          <PaymentStatusBadge status={payment.status} className="text-sm px-3 py-1" />

          {/* Action: Query the simulated gateway's current record */}
          <Button
            variant="outline"
            size="sm"
            onClick={() => void handleQuery()}
            disabled={querying}
            className="gap-2 text-xs font-semibold min-h-11"
          >
            <RotateCw className="w-4 h-4" />
            {t.payment.query}
          </Button>

          {/* Action: Capture Funds */}
          {canCapture && (
            <Button
              variant="primary"
              size="sm"
              onClick={handleOpenCaptureModal}
              className="gap-2 text-xs font-semibold shadow-lg shadow-emerald-900/30"
            >
              <Coins className="w-4 h-4" />
              {t.payment.capture}
            </Button>
          )}

          {/* Action: Issue Refund */}
          {canRefund && (
            <Button
              variant="outline"
              size="sm"
              onClick={handleOpenRefundModal}
              className="gap-2 text-xs font-semibold bg-purple-950/40 border-purple-500/50 hover:bg-purple-900/50 text-purple-200"
            >
              <RotateCcw className="w-4 h-4 text-purple-400" />
              {t.payment.refund}
            </Button>
          )}

          {payment.status === 'PROCESSING' && (
            <span className="inline-flex items-center gap-1.5 px-3 py-1 rounded-full text-xs font-semibold bg-amber-500/20 text-amber-300 border border-amber-500/40">
              <RotateCw className="w-3.5 h-3.5 animate-spin text-amber-400" />
              {t.payment.authorizing}
            </span>
          )}
        </div>
      </div>

      <p role="status" className="text-xs text-slate-400 empty:hidden">{queryResult?.text(language)}</p>
      {integrationOwned && <p className="text-xs text-amber-300">{t.payment.integrationOwned}</p>}
      {payment.currency !== 'MYR' && <p className="text-xs text-amber-300">{t.payment.historical(payment.currency)}</p>}
      {hasMismatchedRefundCurrency && <p role="alert" className="text-xs text-rose-300">{t.payment.currencyMismatch}</p>}

      {/* Success Notification Alert */}
      {actionSuccessMessage && (
        <div className="p-4 rounded-xl bg-emerald-950/40 border border-emerald-500/50 flex items-start justify-between gap-3 text-xs text-emerald-300 shadow-lg animate-in fade-in duration-200">
          <div className="flex items-start gap-2.5">
            <CheckCircle2 className="w-4 h-4 text-emerald-400 shrink-0 mt-0.5" />
            <div>
              <span className="font-bold">{t.payment.completed} </span>
              {actionSuccessMessage.text(language)}
            </div>
          </div>
          <button
            type="button"
            aria-label={t.payment.dismiss}
            onClick={() => setActionSuccessMessage(null)}
            className="text-emerald-400 hover:text-emerald-200"
          >
            <X className="w-4 h-4" />
          </button>
        </div>
      )}

      {payment.status === 'FAILED' && <Card title={t.payment.failed}><p className="text-sm text-rose-300">{payment.failureCode || t.payment.failedHelp}</p></Card>}

      {/* In-Flight Active Processing Banner */}
      {isInFlight && (
        <div className="bg-gradient-to-r from-amber-500/15 via-sky-500/10 to-emerald-500/15 border border-amber-500/30 rounded-xl p-4 shadow-sm">
          <div className="flex flex-col md:flex-row md:items-center justify-between gap-4">
            <div className="flex items-start md:items-center gap-3.5">
              <div className="relative flex items-center justify-center w-9 h-9 rounded-lg bg-amber-500/20 text-amber-400 shrink-0">
                <span className="animate-ping absolute inline-flex h-full w-full rounded-lg bg-amber-400 opacity-30"></span>
                <Radio className="w-5 h-5 text-amber-400 relative z-10 animate-pulse" />
              </div>
              <div>
                <div className="flex items-center gap-2">
                  <h3 className="text-sm font-bold text-amber-300">{t.payment.inFlight}</h3>
                  <span className="inline-flex items-center gap-1.5 px-2.5 py-0.5 rounded-full text-xs font-semibold bg-amber-400/20 text-amber-300 border border-amber-400/40">
                    <span className="w-1.5 h-1.5 rounded-full bg-amber-400 animate-ping"></span>
                    {pollingStopped ? t.demo.pollingStopped : t.payment.polling}
                  </span>
                </div>
                <p className="text-xs text-slate-300 mt-1">
                  {pollingStopped ? t.demo.pollingStoppedHelp : t.payment.inFlightHelp}
                </p>
              </div>
            </div>

            <div className="flex items-center gap-2 text-xs font-mono bg-slate-900/90 px-3 py-1.5 rounded-lg border border-slate-700/70 shrink-0 self-start md:self-auto">
              <span className="text-slate-400 font-semibold">{t.payment.pipeline}</span>
              <span className="text-emerald-400">PostgreSQL Outbox</span>
              <span className="text-slate-400">➔</span>
              <span className="text-sky-400">Kafka Topic</span>
              <span className="text-slate-400">➔</span>
              <span className="text-amber-400">{t.payment.pipelineAcquirer}</span>
            </div>
          </div>
        </div>
      )}

      {/* State Machine Stepper */}
      <StateMachineStepper
        currentStatus={payment.status}
        failureCode={payment.failureCode}
        failureMessage={failureText(payment)}
      />

      {/* Financial & Technical Details Grid */}
      <div className="grid grid-cols-1 lg:grid-cols-2 gap-6">
        {/* Left Column: Financial & Customer Information */}
        <Card
          title={t.payment.financial}
          subtitle={t.payment.financialHelp}
        >
          <div className="space-y-4 text-xs font-sans divide-y divide-slate-700/50">
            <div className="flex justify-between py-2 items-center">
              <span className="text-slate-400 flex items-center gap-1.5">
                <CreditCard className="w-3.5 h-3.5 text-slate-400" />
                {t.payment.authorizedAmount}
              </span>
              <span className="text-base font-bold text-slate-100">
                {formatCentsToCurrency(payment.amountCents, payment.currency)}
              </span>
            </div>

            <div className="flex justify-between py-2 items-center">
              <span className="text-slate-400">{t.payment.currency}</span>
              <span className="font-mono font-semibold text-slate-200">{payment.currency}</span>
            </div>

            <div className="flex justify-between py-2 items-center">
              <span className="text-slate-400">{t.payment.customerId}</span>
              <div className="flex items-center gap-1 font-mono text-slate-300">
                <span>{payment.customerId}</span>
                <CopyButton text={payment.customerId} />
              </div>
            </div>

            {payment.paymentMethodId && (
              <div className="flex justify-between py-2 items-center">
                <span className="text-slate-400">{t.payment.paymentMethodId}</span>
                <div className="flex items-center gap-1 font-mono text-slate-300">
                  <span>{payment.paymentMethodId}</span>
                  <CopyButton text={payment.paymentMethodId} />
                </div>
              </div>
            )}

            <div className="flex justify-between py-2 items-center">
              <span className="text-slate-400">{t.payment.gatewayReference}</span>
              <span className="font-mono text-slate-300">
                {payment.gatewayReference || t.payment.noGatewayReference}
              </span>
            </div>

            {/* Refund Financial Summary (if captured/refunded) */}
            {(payment.status === 'CAPTURED' ||
              payment.status === 'PARTIALLY_REFUNDED' ||
              payment.status === 'REFUNDED') && (
              <div className="flex justify-between py-2 items-center bg-slate-900/60 px-3 rounded-lg border border-slate-700/60">
                <div>
                  <span className="text-slate-400 font-medium">{t.payment.refundedTotal}</span>
                  <span className="text-purple-300 font-mono font-bold ml-2">
                    {hasMismatchedRefundCurrency ? t.payment.unavailable : formatCentsToCurrency(totalRefundedCents, payment.currency)}
                  </span>
                </div>
                <div>
                  <span className="text-slate-400 font-medium">{t.payment.remaining}</span>
                  <span className="text-emerald-400 font-mono font-bold ml-2">
                    {hasMismatchedRefundCurrency ? t.payment.unavailable : formatCentsToCurrency(remainingRefundableCents, payment.currency)}
                  </span>
                </div>
              </div>
            )}
          </div>
        </Card>

        {/* Right Column: Idempotency & Database Integrity */}
        <Card
          title={t.payment.guard}
          subtitle={t.payment.guardHelp}
        >
          <div className="space-y-4 text-xs font-sans divide-y divide-slate-700/50">
            <div className="flex justify-between py-2 items-center">
              <span className="text-slate-400 flex items-center gap-1.5">
                <Key className="w-3.5 h-3.5 text-slate-400" />
                {t.payment.idempotencyKey}
              </span>
              <div className="flex items-center gap-1 font-mono text-slate-200">
                <span>{payment.idempotencyKey}</span>
                <CopyButton text={payment.idempotencyKey} />
              </div>
            </div>

            <div className="flex justify-between py-2 items-center">
              <span className="text-slate-400 flex items-center gap-1.5">
                <Shield className="w-3.5 h-3.5 text-slate-400" />
                {t.payment.lockVersion}
              </span>
              <span className="font-mono bg-slate-900 px-2 py-0.5 rounded border border-slate-700 text-emerald-400">
                v{payment.version}
              </span>
            </div>

            <div className="flex justify-between py-2 items-center">
              <span className="text-slate-400">{t.payment.tenantId}</span>
              <div className="flex items-center gap-1 font-mono text-slate-300">
                <span>{payment.merchantId}</span>
                <CopyButton text={payment.merchantId} />
              </div>
            </div>

            <div className="flex justify-between py-2 items-center">
              <span className="text-slate-400">{t.payment.lastUpdated}</span>
              <span className="text-slate-300 font-mono">{formatDate(payment.updatedAt)}</span>
            </div>
          </div>
        </Card>
      </div>

      {/* Refunds History Section */}
      <Card
        title={t.payment.refunds}
        subtitle={t.payment.refundsHelp}
        action={
          <div className="flex items-center gap-2">
            {canRefund && (
              <Button
                variant="outline"
                size="sm"
                onClick={handleOpenRefundModal}
                className="gap-1.5 text-xs bg-purple-950/30 border-purple-500/40 text-purple-200 hover:bg-purple-900/40"
              >
                <RotateCcw className="w-3.5 h-3.5 text-purple-400" />
                {t.payment.refund}
              </Button>
            )}
            <Button
              variant="ghost"
              size="sm"
              aria-label={t.payment.refreshRefunds}
              onClick={() => refetchRefunds()}
              className="text-xs h-7 px-2 text-slate-400"
            >
              <RotateCw className="w-3.5 h-3.5" />
            </Button>
          </div>
        }
        className="p-0 overflow-hidden"
      >
        {isRefundsLoading ? (
          <div className="py-12 flex justify-center">
            <Spinner />
          </div>
        ) : refunds.length === 0 ? (
          <div className="py-12 text-center">
            <RotateCcw className="w-8 h-8 text-slate-600 mx-auto mb-2 opacity-50" />
            <p className="text-sm font-medium text-slate-300">{t.payment.noRefunds}</p>
            <p className="text-xs text-slate-400 mt-1">
              {payment.status === 'CAPTURED'
                ? t.payment.canRefund
                : t.payment.cannotRefund}
            </p>
          </div>
        ) : (
          <div>
            <div className="data-scroll" role="region" aria-label={t.payment.refundTable} tabIndex={0}>
              <table className="w-full text-left text-xs">
                <thead className="text-xs text-slate-400 uppercase bg-slate-900/80 border-b border-slate-700/60">
                  <tr>
                    <th className="px-4 py-3 font-semibold">{t.payment.refundId}</th>
                    <th className="px-4 py-3 font-semibold">{t.payment.amount}</th>
                    <th className="px-4 py-3 font-semibold">{t.payment.status}</th>
                    <th className="px-4 py-3 font-semibold">{t.payment.reason}</th>
                    <th className="px-4 py-3 font-semibold">{t.payment.idempotencyKey}</th>
                    <th className="px-4 py-3 font-semibold">{t.payment.createdAt}</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-700/40 font-mono">
                  {refunds.map((refund) => (
                    <tr key={refund.id} className="hover:bg-slate-800/40 transition-colors">
                      <td className="px-4 py-3 text-slate-200">
                        <div className="flex items-center gap-1">
                          <span>{truncateId(refund.id, 8)}</span>
                          <CopyButton text={refund.id} />
                        </div>
                      </td>
                      <td className="px-4 py-3 text-purple-300 font-semibold font-sans">
                        {formatCentsToCurrency(refund.amountCents, refund.currency)}
                      </td>
                      <td className="px-4 py-3 font-sans">
                        {getRefundStatusBadge(refund.status)}
                      </td>
                      <td className="px-4 py-3 text-slate-300 font-sans">
                        {refund.reason || <span className="text-slate-400 italic">{t.payment.noReason}</span>}
                      </td>
                      <td className="px-4 py-3 text-slate-400">
                        <div className="flex items-center gap-1">
                          <span>{truncateId(refund.idempotencyKey, 10)}</span>
                          <CopyButton text={refund.idempotencyKey} />
                        </div>
                      </td>
                      <td className="px-4 py-3 text-slate-400 font-sans">
                        {formatDate(refund.createdAt)}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>

            {/* Refunds Summary Banner */}
            <div className="px-4 py-3 bg-slate-900/60 border-t border-slate-700/60 flex flex-wrap items-center justify-between gap-4 text-xs font-sans">
              <div className="flex items-center gap-4">
                <span className="text-slate-400">
                  {t.payment.refundCount(<strong className="text-slate-200">{refunds.length}</strong>)}
                </span>
                <span className="text-slate-400">
                  {t.payment.refundSum(<strong className="text-purple-300 font-mono">
                    {hasMismatchedRefundCurrency ? t.payment.unavailable : formatCentsToCurrency(totalRefundedCents, payment.currency)}
                  </strong>)}
                </span>
              </div>
              <div className="text-slate-400">
                {t.payment.refundable(<strong className="text-emerald-400 font-mono">
                  {hasMismatchedRefundCurrency ? t.payment.unavailable : formatCentsToCurrency(remainingRefundableCents, payment.currency)}
                </strong>)}
              </div>
            </div>
          </div>
        )}
      </Card>

      {/* Webhook deliveries for this payment */}
      {!isDemo() && <Card title={t.payment.deliveries} subtitle={t.payment.deliveriesHelp}>
        {deliveries.isLoading ? <div className="py-6 flex justify-center"><Spinner /></div> :
          deliveries.isError ? <p role="alert" className="text-xs text-rose-300">{t.payment.deliveriesFailed}</p> :
            !deliveries.data?.content.length ? <p className="text-xs text-slate-400">{t.payment.noDeliveries}</p> :
              <ul className="space-y-2 text-xs">
                {deliveries.data.content.map((delivery) => (
                  <li key={delivery.id} className="flex flex-wrap items-center justify-between gap-2 border-b border-slate-700/50 pb-2">
                    <span className="font-mono text-slate-200">{delivery.type}</span>
                    <span className="font-mono text-slate-300">{delivery.state}</span>
                    <span className="text-slate-400">{t.payment.attempts(delivery.attempts)}</span>
                    <span className="text-slate-400">{formatDate(delivery.occurredAt)}</span>
                  </li>
                ))}
              </ul>}
        <p className="mt-3 text-xs text-slate-400"><Link to="/webhooks" className="text-emerald-300 underline">{t.payment.allDeliveries}</Link></p>
      </Card>}

      {/* JSON Metadata Card */}
      <Card
        title={t.payment.metadata}
        subtitle={t.payment.metadataHelp}
        action={<FileJson className="w-4 h-4 text-slate-400" />}
      >
        <pre className="bg-slate-950 p-4 rounded-lg font-mono text-xs text-slate-300 overflow-x-auto border border-slate-800">
          {JSON.stringify(payment.metadata, null, 2)}
        </pre>
      </Card>

      {/* Capture Confirmation Modal */}
      {isCaptureModalOpen && (
        <Modal label={t.payment.captureTitle} onClose={() => { if (!captureMutation.isPending) setIsCaptureModalOpen(false); }} className="max-w-lg">
            <div className="flex items-center justify-between px-6 py-4 border-b border-slate-800 bg-slate-900/90">
              <div className="flex items-center gap-2.5">
                <div className="p-2 rounded-lg bg-emerald-500/15 text-emerald-400 border border-emerald-500/30">
                  <Coins className="w-5 h-5" />
                </div>
                <div>
                  <h3 className="text-base font-bold text-slate-100">{t.payment.captureTitle}</h3>
                  <p className="text-xs text-slate-400">{t.payment.captureHelp}</p>
                </div>
              </div>
              <button
                type="button"
                aria-label={t.payment.closeCapture}
                disabled={captureMutation.isPending}
                onClick={() => setIsCaptureModalOpen(false)}
                className="text-slate-400 hover:text-slate-200"
              >
                <X className="w-5 h-5" />
              </button>
            </div>

            <div className="p-6 space-y-4 text-xs text-slate-300">
              {actionErrorMessage && (
                <div className="p-3 rounded-lg bg-rose-950/50 border border-rose-500/40 text-rose-300 flex items-center gap-2">
                  <AlertTriangle className="w-4 h-4 shrink-0" />
                  <span>{actionErrorMessage.text(language)}</span>
                </div>
              )}

              <div className="bg-slate-950 p-4 rounded-lg border border-slate-800 space-y-2 font-mono">
                <div className="flex flex-wrap justify-between gap-x-3 gap-y-1">
                  <span className="text-slate-400">{t.payment.paymentIdLabel}</span>
                  <span className="text-slate-200">{payment.id}</span>
                </div>
                <div className="flex flex-wrap justify-between gap-x-3 gap-y-1">
                  <span className="text-slate-400">{t.payment.captureAmount}</span>
                  <span className="text-emerald-400 font-bold text-sm">
                    {formatCentsToCurrency(payment.amountCents, payment.currency)}
                  </span>
                </div>
                <div className="flex flex-wrap justify-between gap-x-3 gap-y-1">
                  <span className="text-slate-400">{t.payment.customerIdLabel}</span>
                  <span className="text-slate-300">{payment.customerId}</span>
                </div>
              </div>

              <div className="space-y-2">
                <Input
                  label={t.payment.captureKey}
                  value={captureIdempotencyKey}
                  readOnly={isDemo()}
                  onChange={(e) => setCaptureIdempotencyKey(e.target.value)}
                  className="font-mono text-xs"
                />
                <p className="text-xs text-slate-400">
                  {t.payment.captureKeyHelp}
                </p>
              </div>

              <div className="p-3 rounded-lg bg-slate-800/60 border border-slate-700/60 text-xs text-slate-400 flex items-start gap-2.5">
                <Scale className="w-4 h-4 text-emerald-400 shrink-0 mt-0.5" />
                <div>
                  <strong>{t.payment.mechanics}</strong> {t.payment.mechanicsHelp}
                </div>
              </div>
            </div>

            <div className="px-6 py-4 bg-slate-900/90 border-t border-slate-800 flex items-center justify-end gap-3">
              <Button
                variant="secondary"
                size="sm"
                onClick={() => setIsCaptureModalOpen(false)}
                disabled={captureMutation.isPending}
              >
                {t.common.cancel}
              </Button>
              <Button
                variant="primary"
                size="sm"
                onClick={handleConfirmCapture}
                isLoading={captureMutation.isPending}
                className="gap-1.5"
              >
                <CheckCircle2 className="w-4 h-4" />
                {t.payment.confirmCapture}
              </Button>
            </div>
        </Modal>
      )}

      {/* Issue Refund Modal */}
      {isRefundModalOpen && (
        <Modal label={t.payment.refundTitle} onClose={() => { if (!refundMutation.isPending) setIsRefundModalOpen(false); }} className="max-w-lg">
            <div className="flex items-center justify-between px-6 py-4 border-b border-slate-800 bg-slate-900/90">
              <div className="flex items-center gap-2.5">
                <div className="p-2 rounded-lg bg-purple-500/15 text-purple-400 border border-purple-500/30">
                  <RotateCcw className="w-5 h-5" />
                </div>
                <div>
                  <h3 className="text-base font-bold text-slate-100">{t.payment.refundTitle}</h3>
                  <p className="text-xs text-slate-400">{t.payment.refundHelp}</p>
                </div>
              </div>
              <button
                type="button"
                aria-label={t.payment.closeRefund}
                disabled={refundMutation.isPending}
                onClick={() => setIsRefundModalOpen(false)}
                className="text-slate-400 hover:text-slate-200"
              >
                <X className="w-5 h-5" />
              </button>
            </div>

            <form onSubmit={handleConfirmRefund}>
              <div className="p-6 space-y-4 text-xs text-slate-300">
                {actionErrorMessage && (
                  <div className="p-3 rounded-lg bg-rose-950/50 border border-rose-500/40 text-rose-300 flex items-center gap-2">
                    <AlertTriangle className="w-4 h-4 shrink-0" />
                    <span>{actionErrorMessage.text(language)}</span>
                  </div>
                )}

                <div className="bg-slate-950 p-4 rounded-lg border border-slate-800 space-y-2 font-mono">
                  <div className="flex flex-wrap justify-between gap-x-3 gap-y-1">
                    <span className="text-slate-400">{t.payment.paymentIdLabel}</span>
                    <span className="text-slate-200">{payment.id}</span>
                  </div>
                  <div className="flex flex-wrap justify-between gap-x-3 gap-y-1">
                    <span className="text-slate-400">{t.payment.originalAmount}</span>
                    <span className="text-slate-200">
                      {formatCentsToCurrency(payment.amountCents, payment.currency)}
                    </span>
                  </div>
                  <div className="flex flex-wrap justify-between gap-x-3 gap-y-1">
                    <span className="text-slate-400">{t.payment.alreadyRefunded}</span>
                    <span className="text-purple-400">
                      {hasMismatchedRefundCurrency ? t.payment.unavailable : formatCentsToCurrency(totalRefundedCents, payment.currency)}
                    </span>
                  </div>
                  <div className="flex justify-between border-t border-slate-800 pt-1.5 font-bold">
                    <span className="text-slate-400">{t.payment.maxRefundable}</span>
                    <span className="text-emerald-400">
                      {hasMismatchedRefundCurrency ? t.payment.unavailable : formatCentsToCurrency(remainingRefundableCents, payment.currency)}
                    </span>
                  </div>
                </div>

                <div className="space-y-1.5">
                  <div className="flex items-center justify-between">
                    <label htmlFor="refund-amount" className="block text-xs font-medium text-slate-300">
                      {t.payment.refundAmount(payment.currency)}
                    </label>
                    <button
                      type="button"
                      onClick={() => setRefundAmountMyr((remainingRefundableCents / 100).toFixed(2))}
                      className="text-xs text-emerald-400 hover:text-emerald-300 font-semibold"
                    >
                      {t.payment.fullRemaining(hasMismatchedRefundCurrency ? t.payment.unavailable : formatCentsToCurrency(remainingRefundableCents, payment.currency))}
                    </button>
                  </div>
                  <Input
                    id="refund-amount"
                    type="number"
                    step="0.01"
                    min="0.01"
                    max={(remainingRefundableCents / 100).toFixed(2)}
                    value={refundAmountMyr}
                    onChange={(e) => setRefundAmountMyr(e.target.value)}
                    placeholder="0.00"
                    required
                    className="font-mono text-sm"
                  />
                </div>

                <div className="space-y-1.5">
                  {/* No free text in the demo. KaiPay stores the English text in every language. */}
                  {isDemo() ? <Select
                    label={t.payment.refundReason}
                    value={refundReason}
                    onChange={(e) => setRefundReason(e.target.value)}
                    options={[{ value: '', label: t.payment.noReason }, ...demoReasons.map((reason) => (
                      { value: en.demo.refundReasons[reason], label: t.demo.refundReasons[reason] }))]}
                  /> : <Input
                    label={t.payment.refundReason}
                    placeholder={t.payment.refundReasonExample}
                    value={refundReason}
                    onChange={(e) => setRefundReason(e.target.value)}
                  />}
                </div>

                <div className="space-y-1.5">
                  <Input
                    label={t.payment.idempotencyKey}
                    value={refundIdempotencyKey}
                    readOnly={isDemo()}
                    onChange={(e) => setRefundIdempotencyKey(e.target.value)}
                    className="font-mono text-xs"
                  />
                </div>
              </div>

              <div className="px-6 py-4 bg-slate-900/90 border-t border-slate-800 flex items-center justify-end gap-3">
                <Button
                  type="button"
                  variant="secondary"
                  size="sm"
                  onClick={() => setIsRefundModalOpen(false)}
                  disabled={refundMutation.isPending}
                >
                  {t.common.cancel}
                </Button>
                <Button
                  type="submit"
                  variant="primary"
                  size="sm"
                  isLoading={refundMutation.isPending}
                  className="gap-1.5 bg-purple-700 hover:bg-purple-800 text-white"
                >
                  <RotateCcw className="w-4 h-4" />
                  {t.payment.processRefund}
                </Button>
              </div>
            </form>
        </Modal>
      )}
    </div>
  );
};
