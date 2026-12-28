package com.lky.kaipay.refund;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.ledger.audit.AccountingAuditRequest;
import com.lky.kaipay.ledger.audit.InternalAccountingAudit;
import com.lky.kaipay.ledger.service.LedgerService;
import com.lky.kaipay.ledger.service.MerchantBalanceService;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.payment.domain.Payment;
import com.lky.kaipay.payment.domain.PaymentStatus;
import com.lky.kaipay.payout.AbstractPayoutIntegrationTest;
import com.lky.kaipay.payout.domain.PayoutStatus;
import com.lky.kaipay.refund.api.dto.CreateRefundRequest;
import com.lky.kaipay.refund.domain.Refund;
import com.lky.kaipay.refund.domain.RefundStatus;
import com.lky.kaipay.refund.repository.RefundRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Refunds give back 2.9% of everything refunded so far, so a refund in parts ends at the fee of one full refund. */
class RefundFeeIntegrationTest extends AbstractPayoutIntegrationTest {

    @Autowired private LedgerService ledger;
    @Autowired private RefundRepository refunds;
    @Autowired private MerchantBalanceService balances;
    @Autowired private PlatformTransactionManager transactions;

    @ParameterizedTest
    @ValueSource(longs = {1, 20, 100, 1_152, 4_999, 10_000, 999_899})
    void anySplitEndsAtTheFeeOfOneFullRefund(long gross) {
        Random random = new Random(gross);
        for (int split = 0; split < 3; split++) {
            Merchant merchant = merchant("Split refund");
            UUID payment = captureUndated(merchant, gross);
            long refunded = 0;
            while (refunded < gross) {
                long left = gross - refunded;
                // Many are tiny: alone, such a refund would round to no fee or to a whole sen.
                long amount = random.nextInt(3) == 0 ? random.nextLong(1, left + 1) : Math.min(left, random.nextLong(1, 60));
                refund(merchant, payment, amount);
                refunded += amount;
                assertThat(feeReturned(payment)).as("after %s of %s sen", refunded, gross).isEqualTo(percentage(refunded));
            }
            assertThat(status(payment)).isEqualTo("REFUNDED");
            assertThat(liabilityBalance(merchant.getId())).isEqualTo(captureNet(gross) - refundNet(gross));
        }
        assertInvariants();
    }

    /** 18 sen alone round up to 1 sen of fee: 100 sen in all, for a payment that was charged 82. */
    @Test
    void manyTinyRefundsGiveBackNoMoreThanOneFullRefund() {
        Merchant merchant = merchant("Tiny refunds");
        UUID payment = capture(merchant, 1_800, T0.plusSeconds(10));
        for (int i = 0; i < 100; i++) {
            refund(merchant, payment, 18);
        }

        assertThat(status(payment)).isEqualTo("REFUNDED");
        assertThat(feeReturned(payment)).isEqualTo(52);
        assertThat(liabilityBalance(merchant.getId())).as("only the fixed fee stays with the platform").isEqualTo(-30);
        jdbc.update("UPDATE journals SET posted_at = ? WHERE source_type = 'PAYMENT_REFUND'", Timestamp.from(T0.plusSeconds(20)));
        assertThat(payoutService.createForMerchant(merchant.getId(), T0.plusSeconds(60)).payoutId()).as("nothing to pay out").isNull();
        assertInvariants();
    }

    @Test
    void aPaymentThatGotTooMuchBackUnderTheOldRuleGetsNoMoreUntilItIsDue() {
        Merchant merchant = merchant("Old rule, too much");
        UUID payment = captureUndated(merchant, 10_000);
        oldRefund(payment, 3_600, 200); // 200 refunds of 18 sen
        var before = entries(payment);

        refund(merchant, payment, 1_000);
        assertThat(feeReturned(payment)).as("2.9% of 4,600 is 133").isEqualTo(200);
        refund(merchant, payment, 3_000);
        assertThat(feeReturned(payment)).as("2.9% of 7,600").isEqualTo(220);
        refund(merchant, payment, 2_400);

        assertThat(status(payment)).isEqualTo("REFUNDED");
        assertThat(feeReturned(payment)).isEqualTo(290);
        assertThat(entries(payment)).as("no old entry changes").containsAll(before);
        assertInvariants();
    }

    @Test
    void aPaymentThatGotMoreBackThanAFullRefundGivesStillFullyRefunds() {
        Merchant merchant = merchant("Old rule, more than all");
        UUID payment = captureUndated(merchant, 10_000);
        oldRefund(payment, 7_200, 400); // 400 refunds of 18 sen

        refund(merchant, payment, 2_800);

        assertThat(status(payment)).isEqualTo("REFUNDED");
        assertThat(feeReturned(payment)).isEqualTo(400);
        assertThat(liabilityBalance(merchant.getId())).isEqualTo(9_680 - 6_800 - 2_800);
        assertInvariants();
    }

    @Test
    void aRefundNeverGivesBackMoreFeeThanItsOwnAmount() {
        Merchant merchant = merchant("Old rule, too little");
        UUID payment = captureUndated(merchant, 10_000);
        oldRefund(payment, 9_996, 0); // 588 refunds of 17 sen, which gave back nothing

        UUID last = refund(merchant, payment, 4);

        assertThat(status(payment)).isEqualTo("REFUNDED");
        assertThat(feeReturned(payment)).as("290 are due, 4 are refunded").isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ledger_entries WHERE journal_id = ?", Long.class,
                journalOf("PAYMENT_REFUND", last))).as("fee and receivable, no merchant line").isEqualTo(2);
        assertInvariants();
    }

    /** Only damaged records look like this. The audit reports them; the fee follows what the ledger says. */
    @Test
    void theFeeOfARefundWithoutAJournalCountsAsNotReturned() {
        Merchant merchant = merchant("Missing journal");
        UUID payment = captureUndated(merchant, 10_000);
        UUID damaged = refund(merchant, payment, 5_000);
        UUID journal = journalOf("PAYMENT_REFUND", damaged);
        jdbc.update("DELETE FROM ledger_entries WHERE journal_id = ?", journal);
        jdbc.update("DELETE FROM journals WHERE id = ?", journal);

        refund(merchant, payment, 5_000);

        assertThat(feeReturned(payment)).isEqualTo(290);
    }

    @Test
    void refundsAtTheSameTimeCountEachOther() throws Exception {
        Merchant merchant = merchant("Concurrent refunds");
        UUID payment = captureUndated(merchant, 10_000);
        try (var pool = Executors.newFixedThreadPool(4);
             Connection holder = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            holder.setAutoCommit(false);
            try (var lock = holder.prepareStatement("SELECT id FROM payments WHERE id = ? FOR UPDATE")) {
                lock.setObject(1, payment);
                lock.executeQuery();
            }
            List<Future<UUID>> running = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                running.add(pool.submit(() -> refund(merchant, payment, 18)));
            }
            awaitLockWaiters(4, holder, running);
            holder.rollback();
            for (var refund : running) {
                refund.get(15, TimeUnit.SECONDS);
            }
        }
        assertThat(feeReturned(payment)).as("2.9% of 72; each alone would give back 1").isEqualTo(2);
        assertInvariants();
    }

    /** The 1-sen refund is all fee: its journal has no line for the merchant, so it is no part of a payout. */
    @Test
    void payoutBalanceAndAuditAgreeWithRefundsInParts() throws Exception {
        Merchant merchant = merchant("Refunds and payout");
        UUID payment = capture(merchant, 10_000, T0.plusSeconds(10));
        UUID none = refund(merchant, payment, 17, T0.plusSeconds(20));
        UUID onlyFee = refund(merchant, payment, 1, T0.plusSeconds(30));
        UUID large = refund(merchant, payment, 5_000, T0.plusSeconds(40));
        assertThat(feeReturned(payment)).isEqualTo(percentage(5_018)).isEqualTo(146);

        var balance = balances.getMerchantBalance(merchant.getId());
        long due = 9_680 - (5_018 - 146);
        assertThat(balance.getAvailableBalanceCents()).isEqualTo(due);
        assertThat(balance.getTotalFeesCents()).isEqualTo(320 - 146);
        assertThat(balance.getTotalRefundsCents()).isEqualTo(5_018);

        var payout = payoutService.createForMerchant(merchant.getId(), T0.plusSeconds(50));
        assertThat(payout.amountCents()).isEqualTo(due);
        assertThat(itemJournals(payout.payoutId())).containsExactly(journalOf("PAYMENT_CAPTURE", payment),
                journalOf("PAYMENT_REFUND", none), journalOf("PAYMENT_REFUND", large)).doesNotContain(journalOf("PAYMENT_REFUND", onlyFee));
        payoutService.complete(payout.payoutId(), PayoutStatus.PAID);
        assertThat(liabilityBalance(merchant.getId())).isZero();
        assertInvariants();
        assertCleanAudit(merchant);
    }

    private UUID refund(Merchant merchant, UUID payment, long amount) {
        return refundService.createRefund(merchant.getId(), payment, "ref-fee-" + UUID.randomUUID(),
                CreateRefundRequest.builder().amountCents(amount).build()).getId();
    }

    /** Stands for refunds from before the rule, when each was rounded on its own. */
    private void oldRefund(UUID payment, long amount, long fee) {
        new TransactionTemplate(transactions).executeWithoutResult(ignored -> {
            Payment stored = paymentRepository.findById(payment).orElseThrow();
            Refund refund = refunds.save(Refund.builder().payment(stored).merchant(stored.getMerchant()).amountCents(amount)
                    .currency("MYR").status(RefundStatus.COMPLETED).idempotencyKey("ref-old-" + UUID.randomUUID()).build());
            stored.transitionTo(PaymentStatus.PARTIALLY_REFUNDED);
            ledger.recordPaymentRefund(stored, refund, fee, UUID.randomUUID());
        });
    }

    /** 2.9%, half a sen rounded up, in exact decimals. */
    private static long percentage(long amount) {
        return BigDecimal.valueOf(amount).multiply(new BigDecimal("0.029")).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    private long feeReturned(UUID payment) {
        return entries(payment).stream().filter(entry -> entry.get("account_type").equals("REVENUE"))
                .mapToLong(entry -> ((Number) entry.get("amount_cents")).longValue()).sum();
    }

    private List<Map<String, Object>> entries(UUID payment) {
        return jdbc.queryForList("""
                SELECT e.id, e.entry_type, e.amount_cents, a.account_type FROM refunds r
                JOIN journals j ON j.source_type = 'PAYMENT_REFUND' AND j.source_id = r.id::text
                JOIN ledger_entries e ON e.journal_id = j.id JOIN accounts a ON a.id = e.account_id
                WHERE r.payment_id = ?""", payment);
    }

    private String status(UUID payment) {
        return jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, payment);
    }

    private void assertCleanAudit(Merchant merchant) throws Exception {
        // The payout's own journals were posted just now. The others keep their dates, which the payout's items repeat.
        jdbc.update("UPDATE journals SET posted_at = ? WHERE merchant_id = ? AND source_type = 'SETTLEMENT'",
                Timestamp.from(T0.plusSeconds(55)), merchant.getId());
        JsonNode report;
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            report = new ObjectMapper().readTree(new InternalAccountingAudit().run(connection,
                    new AccountingAuditRequest(merchant.getId(), T0, T0.plusSeconds(60)), "refund-fee-test"));
        }
        // One payment, three refunds, one payout and six journals.
        assertThat(report.path("observations")).hasSize(11).allSatisfy(observation ->
                assertThat(observation.path("classification").asText()).as(observation.toString()).isEqualTo("CONSISTENT"));
    }
}
