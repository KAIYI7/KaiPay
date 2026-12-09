package com.lky.kaipay.payout.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "payouts")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Payout {

    @Id
    private UUID id;

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Column(name = "cutoff", nullable = false, updatable = false)
    private Instant cutoff;

    @Column(name = "amount_cents", nullable = false, updatable = false)
    private long amountCents;

    @Column(name = "currency", nullable = false, updatable = false, length = 3)
    private String currency;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private PayoutStatus status;

    @Column(name = "item_count", nullable = false, updatable = false)
    private int itemCount;

    @Column(name = "create_journal_id", nullable = false, updatable = false)
    private UUID createJournalId;

    @Column(name = "paid_journal_id")
    private UUID paidJournalId;

    @Column(name = "failed_journal_id")
    private UUID failedJournalId;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    public static Payout pending(UUID id, UUID merchantId, Instant cutoff, long amountCents, String currency,
                                 int itemCount, UUID createJournalId) {
        if (amountCents <= 0) {
            throw new IllegalArgumentException("Payout amount must be positive");
        }
        if (itemCount <= 0) {
            throw new IllegalArgumentException("Payout must contain at least one item");
        }
        Payout payout = new Payout();
        payout.id = Objects.requireNonNull(id);
        payout.merchantId = Objects.requireNonNull(merchantId);
        payout.cutoff = Objects.requireNonNull(cutoff);
        payout.amountCents = amountCents;
        payout.currency = Objects.requireNonNull(currency);
        payout.itemCount = itemCount;
        payout.createJournalId = Objects.requireNonNull(createJournalId);
        payout.status = PayoutStatus.PENDING;
        return payout;
    }

    public void markPaid(UUID journalId, Instant completedAt) {
        transition(PayoutStatus.PAID, completedAt);
        this.paidJournalId = Objects.requireNonNull(journalId);
    }

    public void markFailed(UUID journalId, Instant completedAt) {
        transition(PayoutStatus.FAILED, completedAt);
        this.failedJournalId = Objects.requireNonNull(journalId);
    }

    private void transition(PayoutStatus next, Instant completedAt) {
        if (!status.canTransitionTo(next)) {
            throw new IllegalStateException("Payout cannot move from " + status + " to " + next);
        }
        this.status = next;
        this.completedAt = Objects.requireNonNull(completedAt);
    }
}
