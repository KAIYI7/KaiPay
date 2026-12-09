package com.lky.kaipay.payout.domain;

import com.lky.kaipay.ledger.domain.JournalSourceType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** One merchant-liability journal paid out by a payout, with its signed effect on that account. */
@Entity
@Table(name = "payout_items")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PayoutItem implements Persistable<UUID> {

    @Id
    private UUID id;

    @Column(name = "payout_id", nullable = false, updatable = false)
    private UUID payoutId;

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Column(name = "journal_id", nullable = false, updatable = false)
    private UUID journalId;

    @Column(name = "amount_cents", nullable = false, updatable = false)
    private long amountCents;

    @Enumerated(EnumType.STRING)
    @Column(name = "source_type", nullable = false, updatable = false, length = 50)
    private JournalSourceType sourceType;

    @Column(name = "posted_at", nullable = false, updatable = false)
    private Instant postedAt;

    /** Items are insert-only with an assigned id: persist directly instead of a merge that first selects. */
    @Transient
    private boolean fresh = true;

    @Override
    public boolean isNew() {
        return fresh;
    }

    @PostLoad
    @PostPersist
    void markStored() {
        fresh = false;
    }

    public static PayoutItem of(UUID payoutId, UUID merchantId, UnpaidJournal journal) {
        if (journal.amountCents() == 0) {
            throw new IllegalArgumentException("Payout item amount must not be zero");
        }
        PayoutItem item = new PayoutItem();
        item.id = UUID.randomUUID();
        item.payoutId = Objects.requireNonNull(payoutId);
        item.merchantId = Objects.requireNonNull(merchantId);
        item.journalId = Objects.requireNonNull(journal.journalId());
        item.amountCents = journal.amountCents();
        item.sourceType = Objects.requireNonNull(journal.sourceType());
        item.postedAt = Objects.requireNonNull(journal.postedAt());
        return item;
    }
}
