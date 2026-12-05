import React, { useEffect, useRef, useState } from 'react';
import { useParams, Link } from 'react-router-dom';
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { paymentsApi } from '../../api/paymentsApi';
import { refundApi } from '../../api/refundApi';
import { webhookApi } from '../../api/webhookApi';
import { isIntegrationPayment } from '../../utils/integration';
import { useMerchant } from '../../context/MerchantContext';
import { RefundStatus } from '../../models/refund';
import { Card } from '../../components/common/Card';
import { Modal } from '../../components/common/Modal';
import { Button } from '../../components/common/Button';
import { Input } from '../../components/common/Input';
import { Badge } from '../../components/common/Badge';
import { PaymentStatusBadge } from '../../components/payment/PaymentStatusBadge';
import { StateMachineStepper } from '../../components/payment/StateMachineStepper';
import { CopyButton } from '../../components/common/CopyButton';
import { Spinner } from '../../components/common/Spinner';
import { formatCentsToCurrency, formatDate, generateIdempotencyKey, parseMyrToSen, truncateId } from '../../utils/formatters';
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
  const [actionSuccessMessage, setActionSuccessMessage] = useState<string | null>(null);
  const [actionErrorMessage, setActionErrorMessage] = useState<string | null>(null);
  const [queryResult, setQueryResult] = useState<string | null>(null);
  const [querying, setQuerying] = useState(false);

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
      return status === 'CREATED' || status === 'PROCESSING' ? 1000 : false;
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
    enabled: !!id,
  });

  // Query: re-read the payment, its refunds and its webhook deliveries.
  const handleQuery = async () => {
    setQuerying(true);
    const results = await Promise.all([refetchPayment(), refetchRefunds(), deliveries.refetch()]);
    if (!isCurrentView.current) return;
    const failed = ['payment', 'refunds', 'webhook deliveries'].filter((_, index) => results[index].isError);
    const at = new Date().toLocaleTimeString();
    setQueryResult(failed.length
      ? `Queried at ${at}: could not re-read ${failed.join(', ')}. Showing the last known values.`
      : `Queried at ${at}: payment, refunds and webhook deliveries re-read.`);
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
      setActionSuccessMessage(
        `Payment ${updatedPayment.id} successfully captured! Settled ${formatCentsToCurrency(
          updatedPayment.amountCents,
          updatedPayment.currency
        )} to double-entry ledger.`
      );
    },
    onError: (err: Error) => {
      if (!isCurrentView.current) return;
      setActionErrorMessage(err.message || 'Failed to capture payment');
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
      setActionSuccessMessage(
        `Refund ${refund.id} of ${formatCentsToCurrency(
          refund.amountCents,
          refund.currency
        )} successfully processed with status ${refund.status}!`
      );
      setRefundAmountMyr('');
      setRefundReason('');
    },
    onError: (err: Error) => {
      if (!isCurrentView.current) return;
      setActionErrorMessage(err.message || 'Failed to create refund');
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
      setActionErrorMessage('Please enter a positive MYR refund amount with at most two decimal places within the safe integer range.');
      return;
    }
    if (amountCents > remainingRefundableCents) {
      setActionErrorMessage(
        `Refund amount exceeds remaining refundable amount (${formatCentsToCurrency(
          remainingRefundableCents,
          payment?.currency
        )}).`
      );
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
            Back to Payments
          </Button>
        </Link>
        <Card className="p-8 text-center">
          <h3 className="text-base font-semibold text-rose-400">Payment Not Found</h3>
          <p className="text-xs text-slate-400 mt-1">
            {(paymentError as Error)?.message || 'The payment ID does not exist or belongs to another merchant.'}
          </p>
        </Card>
      </div>
    );
  }

  // A payment created through the integration API (SettleTable) stays read only here: a capture or refund would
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
              Payments
            </Button>
          </Link>
          <div className="flex items-center gap-3">
            <div className="min-w-0"><h1 className="text-2xl font-bold text-slate-100">Payment details</h1><p className="text-sm font-mono text-slate-300 break-all mt-1">{payment.id}</p></div>
            <CopyButton text={payment.id} />
          </div>
          <p className="text-xs text-slate-400">
            Created on {formatDate(payment.createdAt)} • Version {payment.version}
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
            Query (simulated gateway)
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
              Capture Funds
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
              Issue Refund
            </Button>
          )}

          {payment.status === 'PROCESSING' && (
            <span className="inline-flex items-center gap-1.5 px-3 py-1 rounded-full text-xs font-semibold bg-amber-500/20 text-amber-300 border border-amber-500/40">
              <RotateCw className="w-3.5 h-3.5 animate-spin text-amber-400" />
              Attempting Acquirer Authorization (Non-Blocking Retries)
            </span>
          )}
        </div>
      </div>

      <p role="status" className="text-xs text-slate-400 empty:hidden">{queryResult}</p>
      {integrationOwned && <p className="text-xs text-amber-300">Created by an integration (SettleTable) — read only. Capture and refund are not offered here, so the integration's record stays consistent.</p>}
      {payment.currency !== 'MYR' && <p className="text-xs text-amber-300">Historical {payment.currency} record. New captures and refunds support MYR only.</p>}
      {hasMismatchedRefundCurrency && <p role="alert" className="text-xs text-rose-300">Refund currency mismatch. Financial totals and new refunds are unavailable.</p>}

      {/* Success Notification Alert */}
      {actionSuccessMessage && (
        <div className="p-4 rounded-xl bg-emerald-950/40 border border-emerald-500/50 flex items-start justify-between gap-3 text-xs text-emerald-300 shadow-lg animate-in fade-in duration-200">
          <div className="flex items-start gap-2.5">
            <CheckCircle2 className="w-4 h-4 text-emerald-400 shrink-0 mt-0.5" />
            <div>
              <span className="font-bold">Action Completed: </span>
              {actionSuccessMessage}
            </div>
          </div>
          <button
            type="button"
            aria-label="Dismiss action notification"
            onClick={() => setActionSuccessMessage(null)}
            className="text-emerald-400 hover:text-emerald-200"
          >
            <X className="w-4 h-4" />
          </button>
        </div>
      )}

      {payment.status === 'FAILED' && <Card title="Payment failed"><p className="text-sm text-rose-300">{payment.failureCode || 'Payment processing failed'}</p></Card>}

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
                  <h3 className="text-sm font-bold text-amber-300">Transaction In-Flight: Asynchronous Processing</h3>
                  <span className="inline-flex items-center gap-1.5 px-2.5 py-0.5 rounded-full text-xs font-semibold bg-amber-400/20 text-amber-300 border border-amber-400/40">
                    <span className="w-1.5 h-1.5 rounded-full bg-amber-400 animate-ping"></span>
                    Live Polling Active (1s)
                  </span>
                </div>
                <p className="text-xs text-slate-300 mt-1">
                  The Kafka consumer worker and mock bank acquirer are asynchronously processing this transaction. UI
                  updates automatically.
                </p>
              </div>
            </div>

            <div className="flex items-center gap-2 text-xs font-mono bg-slate-900/90 px-3 py-1.5 rounded-lg border border-slate-700/70 shrink-0 self-start md:self-auto">
              <span className="text-slate-400 font-semibold">Event Pipeline:</span>
              <span className="text-emerald-400">PostgreSQL Outbox</span>
              <span className="text-slate-400">➔</span>
              <span className="text-sky-400">Kafka Topic</span>
              <span className="text-slate-400">➔</span>
              <span className="text-amber-400">Bank Acquirer</span>
            </div>
          </div>
        </div>
      )}

      {/* State Machine Stepper */}
      <StateMachineStepper
        currentStatus={payment.status}
        failureCode={payment.failureCode}
        failureMessage={payment.failureMessage}
      />

      {/* Financial & Technical Details Grid */}
      <div className="grid grid-cols-1 lg:grid-cols-2 gap-6">
        {/* Left Column: Financial & Customer Information */}
        <Card
          title="Financial & Customer Information"
          subtitle="Core transaction attributes stored in PostgreSQL"
        >
          <div className="space-y-4 text-xs font-sans divide-y divide-slate-700/50">
            <div className="flex justify-between py-2 items-center">
              <span className="text-slate-400 flex items-center gap-1.5">
                <CreditCard className="w-3.5 h-3.5 text-slate-400" />
                Original Authorized Amount
              </span>
              <span className="text-base font-bold text-slate-100">
                {formatCentsToCurrency(payment.amountCents, payment.currency)}
              </span>
            </div>

            <div className="flex justify-between py-2 items-center">
              <span className="text-slate-400">Currency</span>
              <span className="font-mono font-semibold text-slate-200">{payment.currency}</span>
            </div>

            <div className="flex justify-between py-2 items-center">
              <span className="text-slate-400">Customer ID</span>
              <div className="flex items-center gap-1 font-mono text-slate-300">
                <span>{payment.customerId}</span>
                <CopyButton text={payment.customerId} />
              </div>
            </div>

            {payment.paymentMethodId && (
              <div className="flex justify-between py-2 items-center">
                <span className="text-slate-400">Payment Method ID</span>
                <div className="flex items-center gap-1 font-mono text-slate-300">
                  <span>{payment.paymentMethodId}</span>
                  <CopyButton text={payment.paymentMethodId} />
                </div>
              </div>
            )}

            <div className="flex justify-between py-2 items-center">
              <span className="text-slate-400">Gateway Reference</span>
              <span className="font-mono text-slate-300">
                {payment.gatewayReference || '— (In-Flight / Simulated)'}
              </span>
            </div>

            {/* Refund Financial Summary (if captured/refunded) */}
            {(payment.status === 'CAPTURED' ||
              payment.status === 'PARTIALLY_REFUNDED' ||
              payment.status === 'REFUNDED') && (
              <div className="flex justify-between py-2 items-center bg-slate-900/60 px-3 rounded-lg border border-slate-700/60">
                <div>
                  <span className="text-slate-400 font-medium">Refunded Total:</span>
                  <span className="text-purple-300 font-mono font-bold ml-2">
                    {hasMismatchedRefundCurrency ? 'Unavailable: currency mismatch' : formatCentsToCurrency(totalRefundedCents, payment.currency)}
                  </span>
                </div>
                <div>
                  <span className="text-slate-400 font-medium">Remaining:</span>
                  <span className="text-emerald-400 font-mono font-bold ml-2">
                    {hasMismatchedRefundCurrency ? 'Unavailable: currency mismatch' : formatCentsToCurrency(remainingRefundableCents, payment.currency)}
                  </span>
                </div>
              </div>
            )}
          </div>
        </Card>

        {/* Right Column: Idempotency & Database Integrity */}
        <Card
          title="Idempotency & Concurrency Guard"
          subtitle="Multi-tenant consistency metadata"
        >
          <div className="space-y-4 text-xs font-sans divide-y divide-slate-700/50">
            <div className="flex justify-between py-2 items-center">
              <span className="text-slate-400 flex items-center gap-1.5">
                <Key className="w-3.5 h-3.5 text-slate-400" />
                Idempotency Key
              </span>
              <div className="flex items-center gap-1 font-mono text-slate-200">
                <span>{payment.idempotencyKey}</span>
                <CopyButton text={payment.idempotencyKey} />
              </div>
            </div>

            <div className="flex justify-between py-2 items-center">
              <span className="text-slate-400 flex items-center gap-1.5">
                <Shield className="w-3.5 h-3.5 text-slate-400" />
                Optimistic Lock Version
              </span>
              <span className="font-mono bg-slate-900 px-2 py-0.5 rounded border border-slate-700 text-emerald-400">
                v{payment.version}
              </span>
            </div>

            <div className="flex justify-between py-2 items-center">
              <span className="text-slate-400">Merchant Tenant ID</span>
              <div className="flex items-center gap-1 font-mono text-slate-300">
                <span>{payment.merchantId}</span>
                <CopyButton text={payment.merchantId} />
              </div>
            </div>

            <div className="flex justify-between py-2 items-center">
              <span className="text-slate-400">Last Updated</span>
              <span className="text-slate-300 font-mono">{formatDate(payment.updatedAt)}</span>
            </div>
          </div>
        </Card>
      </div>

      {/* Refunds History Section */}
      <Card
        title="Refunds History"
        subtitle="List of all partial and full refund transactions for this payment"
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
                Issue Refund
              </Button>
            )}
            <Button
              variant="ghost"
              size="sm"
              aria-label="Refresh refunds"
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
            <p className="text-sm font-medium text-slate-300">No refunds recorded for this payment</p>
            <p className="text-xs text-slate-400 mt-1">
              {payment.status === 'CAPTURED'
                ? 'You can issue full or partial refunds against this captured transaction.'
                : 'Refunds can only be issued once the payment is captured.'}
            </p>
          </div>
        ) : (
          <div>
            <div className="data-scroll" role="region" aria-label="Refund history table" tabIndex={0}>
              <table className="w-full text-left text-xs">
                <thead className="text-xs text-slate-400 uppercase bg-slate-900/80 border-b border-slate-700/60">
                  <tr>
                    <th className="px-4 py-3 font-semibold">Refund ID</th>
                    <th className="px-4 py-3 font-semibold">Amount</th>
                    <th className="px-4 py-3 font-semibold">Status</th>
                    <th className="px-4 py-3 font-semibold">Reason</th>
                    <th className="px-4 py-3 font-semibold">Idempotency Key</th>
                    <th className="px-4 py-3 font-semibold">Created At</th>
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
                        {refund.reason || <span className="text-slate-400 italic">No reason provided</span>}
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
                  Total Refunds Issued: <strong className="text-slate-200">{refunds.length}</strong>
                </span>
                <span className="text-slate-400">
                  Total Settled Refund Amount:{' '}
                  <strong className="text-purple-300 font-mono">
                    {hasMismatchedRefundCurrency ? 'Unavailable: currency mismatch' : formatCentsToCurrency(totalRefundedCents, payment.currency)}
                  </strong>
                </span>
              </div>
              <div className="text-slate-400">
                Remaining Refundable:{' '}
                <strong className="text-emerald-400 font-mono">
                  {hasMismatchedRefundCurrency ? 'Unavailable: currency mismatch' : formatCentsToCurrency(remainingRefundableCents, payment.currency)}
                </strong>
              </div>
            </div>
          </div>
        )}
      </Card>

      {/* Webhook deliveries for this payment */}
      <Card title="Webhook deliveries for this payment" subtitle="Each delivery's state as the server reports it">
        {deliveries.isLoading ? <div className="py-6 flex justify-center"><Spinner /></div> :
          deliveries.isError ? <p role="alert" className="text-xs text-rose-300">Webhook deliveries could not be loaded.</p> :
            !deliveries.data?.content.length ? <p className="text-xs text-slate-400">No webhook deliveries recorded for this payment.</p> :
              <ul className="space-y-2 text-xs">
                {deliveries.data.content.map((delivery) => (
                  <li key={delivery.id} className="flex flex-wrap items-center justify-between gap-2 border-b border-slate-700/50 pb-2">
                    <span className="font-mono text-slate-200">{delivery.type}</span>
                    <span className="font-mono text-slate-300">{delivery.state}</span>
                    <span className="text-slate-400">{delivery.attempts} attempt{delivery.attempts === 1 ? '' : 's'}</span>
                    <span className="text-slate-400">{formatDate(delivery.occurredAt)}</span>
                  </li>
                ))}
              </ul>}
        <p className="mt-3 text-xs text-slate-400"><Link to="/webhooks" className="text-emerald-300 underline">All webhook deliveries</Link></p>
      </Card>

      {/* JSON Metadata Card */}
      <Card
        title="Custom Metadata (JSONB)"
        subtitle="Unstructured payload stored in PostgreSQL jsonb column"
        action={<FileJson className="w-4 h-4 text-slate-400" />}
      >
        <pre className="bg-slate-950 p-4 rounded-lg font-mono text-xs text-slate-300 overflow-x-auto border border-slate-800">
          {JSON.stringify(payment.metadata, null, 2)}
        </pre>
      </Card>

      {/* Capture Confirmation Modal */}
      {isCaptureModalOpen && (
        <Modal label="Capture Payment Funds" onClose={() => { if (!captureMutation.isPending) setIsCaptureModalOpen(false); }} className="max-w-lg">
            <div className="flex items-center justify-between px-6 py-4 border-b border-slate-800 bg-slate-900/90">
              <div className="flex items-center gap-2.5">
                <div className="p-2 rounded-lg bg-emerald-500/15 text-emerald-400 border border-emerald-500/30">
                  <Coins className="w-5 h-5" />
                </div>
                <div>
                  <h3 className="text-base font-bold text-slate-100">Capture Payment Funds</h3>
                  <p className="text-xs text-slate-400">Record a simulated capture in the ledger</p>
                </div>
              </div>
              <button
                type="button"
                aria-label="Close capture dialog"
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
                  <span>{actionErrorMessage}</span>
                </div>
              )}

              <div className="bg-slate-950 p-4 rounded-lg border border-slate-800 space-y-2 font-mono">
                <div className="flex flex-wrap justify-between gap-x-3 gap-y-1">
                  <span className="text-slate-400">Payment ID:</span>
                  <span className="text-slate-200">{payment.id}</span>
                </div>
                <div className="flex flex-wrap justify-between gap-x-3 gap-y-1">
                  <span className="text-slate-400">Capture Amount:</span>
                  <span className="text-emerald-400 font-bold text-sm">
                    {formatCentsToCurrency(payment.amountCents, payment.currency)}
                  </span>
                </div>
                <div className="flex flex-wrap justify-between gap-x-3 gap-y-1">
                  <span className="text-slate-400">Customer ID:</span>
                  <span className="text-slate-300">{payment.customerId}</span>
                </div>
              </div>

              <div className="space-y-2">
                <Input
                  label="Idempotency Key (Generated Header)"
                  value={captureIdempotencyKey}
                  onChange={(e) => setCaptureIdempotencyKey(e.target.value)}
                  className="font-mono text-xs"
                />
                <p className="text-xs text-slate-400">
                  Guarantees at-most-once capture execution across transient network retries.
                </p>
              </div>

              <div className="p-3 rounded-lg bg-slate-800/60 border border-slate-700/60 text-xs text-slate-400 flex items-start gap-2.5">
                <Scale className="w-4 h-4 text-emerald-400 shrink-0 mt-0.5" />
                <div>
                  <strong>Financial Mechanics:</strong> Capturing posts balancing journals to customer receivable, merchant liability and platform fee accounts. This is simulated accounting, with no bank settlement.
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
                Cancel
              </Button>
              <Button
                variant="primary"
                size="sm"
                onClick={handleConfirmCapture}
                isLoading={captureMutation.isPending}
                className="gap-1.5"
              >
                <CheckCircle2 className="w-4 h-4" />
                Confirm & Capture
              </Button>
            </div>
        </Modal>
      )}

      {/* Issue Refund Modal */}
      {isRefundModalOpen && (
        <Modal label="Issue Payment Refund" onClose={() => { if (!refundMutation.isPending) setIsRefundModalOpen(false); }} className="max-w-lg">
            <div className="flex items-center justify-between px-6 py-4 border-b border-slate-800 bg-slate-900/90">
              <div className="flex items-center gap-2.5">
                <div className="p-2 rounded-lg bg-purple-500/15 text-purple-400 border border-purple-500/30">
                  <RotateCcw className="w-5 h-5" />
                </div>
                <div>
                  <h3 className="text-base font-bold text-slate-100">Issue Payment Refund</h3>
                  <p className="text-xs text-slate-400">Reverse captured funds with double-entry journal reversal</p>
                </div>
              </div>
              <button
                type="button"
                aria-label="Close refund dialog"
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
                    <span>{actionErrorMessage}</span>
                  </div>
                )}

                <div className="bg-slate-950 p-4 rounded-lg border border-slate-800 space-y-2 font-mono">
                  <div className="flex flex-wrap justify-between gap-x-3 gap-y-1">
                    <span className="text-slate-400">Payment ID:</span>
                    <span className="text-slate-200">{payment.id}</span>
                  </div>
                  <div className="flex flex-wrap justify-between gap-x-3 gap-y-1">
                    <span className="text-slate-400">Original Amount:</span>
                    <span className="text-slate-200">
                      {formatCentsToCurrency(payment.amountCents, payment.currency)}
                    </span>
                  </div>
                  <div className="flex flex-wrap justify-between gap-x-3 gap-y-1">
                    <span className="text-slate-400">Already Refunded:</span>
                    <span className="text-purple-400">
                      {hasMismatchedRefundCurrency ? 'Unavailable: currency mismatch' : formatCentsToCurrency(totalRefundedCents, payment.currency)}
                    </span>
                  </div>
                  <div className="flex justify-between border-t border-slate-800 pt-1.5 font-bold">
                    <span className="text-slate-400">Max Refundable:</span>
                    <span className="text-emerald-400">
                      {hasMismatchedRefundCurrency ? 'Unavailable: currency mismatch' : formatCentsToCurrency(remainingRefundableCents, payment.currency)}
                    </span>
                  </div>
                </div>

                <div className="space-y-1.5">
                  <div className="flex items-center justify-between">
                    <label htmlFor="refund-amount" className="block text-xs font-medium text-slate-300">
                      Refund Amount ({payment.currency})
                    </label>
                    <button
                      type="button"
                      onClick={() => setRefundAmountMyr((remainingRefundableCents / 100).toFixed(2))}
                      className="text-xs text-emerald-400 hover:text-emerald-300 font-semibold"
                    >
                      Full Remaining ({hasMismatchedRefundCurrency ? 'Unavailable: currency mismatch' : formatCentsToCurrency(remainingRefundableCents, payment.currency)})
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
                  <Input
                    label="Refund Reason (Optional)"
                    placeholder="e.g., Customer requested return, Order cancelled"
                    value={refundReason}
                    onChange={(e) => setRefundReason(e.target.value)}
                  />
                </div>

                <div className="space-y-1.5">
                  <Input
                    label="Idempotency Key"
                    value={refundIdempotencyKey}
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
                  Cancel
                </Button>
                <Button
                  type="submit"
                  variant="primary"
                  size="sm"
                  isLoading={refundMutation.isPending}
                  className="gap-1.5 bg-purple-700 hover:bg-purple-800 text-white"
                >
                  <RotateCcw className="w-4 h-4" />
                  Process Refund
                </Button>
              </div>
            </form>
        </Modal>
      )}
    </div>
  );
};
