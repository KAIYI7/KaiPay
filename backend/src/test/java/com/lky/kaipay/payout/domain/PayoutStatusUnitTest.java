package com.lky.kaipay.payout.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PayoutStatusUnitTest {

    @Test
    void onlyPendingMovesAndOnlyToATerminalStatus() {
        assertThat(PayoutStatus.PENDING.canTransitionTo(PayoutStatus.PAID)).isTrue();
        assertThat(PayoutStatus.PENDING.canTransitionTo(PayoutStatus.FAILED)).isTrue();
        assertThat(PayoutStatus.PENDING.canTransitionTo(PayoutStatus.PENDING)).isFalse();
        assertThat(PayoutStatus.PENDING.canTransitionTo(null)).isFalse();
        for (PayoutStatus terminal : new PayoutStatus[]{PayoutStatus.PAID, PayoutStatus.FAILED}) {
            assertThat(terminal.isTerminal()).isTrue();
            for (PayoutStatus next : PayoutStatus.values()) {
                assertThat(terminal.canTransitionTo(next)).as("%s -> %s", terminal, next).isFalse();
            }
        }
        assertThat(PayoutStatus.PENDING.isTerminal()).isFalse();
    }

    @Test
    void payoutRecordsExactlyOneTerminalJournal() {
        Payout payout = Payout.pending(UUID.randomUUID(), UUID.randomUUID(), Instant.EPOCH, 100, "MYR", 1, UUID.randomUUID());
        UUID paid = UUID.randomUUID();
        payout.markPaid(paid, Instant.EPOCH);
        assertThat(payout.getStatus()).isEqualTo(PayoutStatus.PAID);
        assertThat(payout.getPaidJournalId()).isEqualTo(paid);
        assertThatThrownBy(() -> payout.markFailed(UUID.randomUUID(), Instant.EPOCH)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> payout.markPaid(UUID.randomUUID(), Instant.EPOCH)).isInstanceOf(IllegalStateException.class);
        assertThat(payout.getFailedJournalId()).isNull();
        assertThat(payout.getPaidJournalId()).isEqualTo(paid);
    }

    @Test
    void aPayoutNeedsAPositiveAmountAndItems() {
        assertThatThrownBy(() -> Payout.pending(UUID.randomUUID(), UUID.randomUUID(), Instant.EPOCH, 0, "MYR", 1, UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Payout.pending(UUID.randomUUID(), UUID.randomUUID(), Instant.EPOCH, -5, "MYR", 1, UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Payout.pending(UUID.randomUUID(), UUID.randomUUID(), Instant.EPOCH, 5, "MYR", 0, UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
