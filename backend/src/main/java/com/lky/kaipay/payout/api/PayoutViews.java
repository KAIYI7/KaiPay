package com.lky.kaipay.payout.api;

import com.lky.kaipay.ledger.domain.JournalSourceType;
import com.lky.kaipay.payout.domain.PayoutStatus;

import java.time.Instant;
import java.util.UUID;

/** Explicit browser contract for simulated payouts: identifiers, states, MYR sen and times only. */
public final class PayoutViews {
    private PayoutViews() {}

    /** completedAt is null while PENDING. */
    public record PayoutView(UUID payoutId, UUID merchantId, PayoutStatus status, long amountCents, String currency,
                             int itemCount, Instant cutoffExclusive, Instant createdAt, Instant completedAt) {}

    /**
     * One statement line with its signed effect on the merchant balance. paymentId is set for a capture or refund,
     * refundId for a refund, and returnedPayoutId for money that came back from an earlier FAILED payout.
     */
    public record PayoutItemView(UUID journalId, JournalSourceType sourceType, long amountCents, String currency,
                                 Instant postedAt, UUID paymentId, UUID refundId, UUID returnedPayoutId) {}
}
