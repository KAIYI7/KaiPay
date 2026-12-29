package com.lky.kaipay.payout;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.ledger.audit.AccountingAuditRequest;
import com.lky.kaipay.ledger.audit.InternalAccountingAudit;
import com.lky.kaipay.ledger.service.LedgerService;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.payout.domain.PayoutStatus;
import com.lky.kaipay.payout.service.PayoutService.CreateOutcome;
import com.lky.kaipay.payout.service.PayoutService.CreateResult;
import com.lky.kaipay.payout.service.PayoutService.SettleOutcome;
import com.lky.kaipay.payout.service.PayoutService.SettleResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.DriverManager;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

class PayoutLifecycleIntegrationTest extends AbstractPayoutIntegrationTest {

    @Autowired private LedgerService ledgerService;

    private CreateOutcome only(List<CreateOutcome> outcomes, Merchant merchant) {
        return outcomes.stream().filter(o -> o.merchantId().equals(merchant.getId())).findFirst().orElseThrow();
    }

    @Test
    void captureIsPaidOutThenSettledPaidWithBalancedJournals() {
        Merchant merchant = merchant("Payout lifecycle");
        UUID payment = capture(merchant, 10_000, T0.plusSeconds(60));
        long net = captureNet(10_000);
        long receivableBefore = systemBalance(RECEIVABLE);
        Instant cutoff = T0.plusSeconds(3600);

        CreateOutcome created = only(payoutService.createPayouts(cutoff), merchant);
        assertThat(created.result()).isEqualTo(CreateResult.CREATED);
        assertThat(created.amountCents()).isEqualTo(net);
        assertThat(created.itemCount()).isEqualTo(1);
        assertThat(itemJournals(created.payoutId())).containsExactly(journalOf("PAYMENT_CAPTURE", payment));
        assertThat(payout(created.payoutId())).containsEntry("status", "PENDING").containsEntry("currency", "MYR");
        assertThat(liabilityBalance(merchant.getId())).isZero();
        assertThat(systemBalance(IN_TRANSIT)).isEqualTo(net);
        assertInvariants();

        // Re-running the same cycle returns the existing payout and posts nothing.
        CreateOutcome again = only(payoutService.createPayouts(cutoff), merchant);
        assertThat(again.result()).isEqualTo(CreateResult.EXISTING);
        assertThat(again.payoutId()).isEqualTo(created.payoutId());
        assertThat(payoutCount()).isEqualTo(1);

        List<SettleOutcome> settled = payoutService.settle(cutoff, Set.of());
        assertThat(settled).singleElement().satisfies(s -> {
            assertThat(s.payoutId()).isEqualTo(created.payoutId());
            assertThat(s.result()).isEqualTo(SettleResult.PAID);
        });
        Map<String, Object> paid = payout(created.payoutId());
        assertThat(paid).containsEntry("status", "PAID");
        assertThat(paid.get("paid_journal_id")).isNotNull();
        assertThat(paid.get("completed_at")).isNotNull();
        assertThat(systemBalance(IN_TRANSIT)).isZero();
        // The receivable (a debit-normal asset, so its credit-minus-debit sum is negative) is credited by the payout.
        assertThat(systemBalance(RECEIVABLE)).isEqualTo(receivableBefore + net);
        assertInvariants();

        // A repeated settle changes nothing.
        assertThat(payoutService.settle(cutoff, Set.of())).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM journals WHERE source_type = 'SETTLEMENT'", Long.class)).isEqualTo(2);
    }

    @Test
    void twoCapturesAndARefundBecomeOnePayoutWithThreeLines() {
        Merchant merchant = merchant("Payout statement");
        UUID first = capture(merchant, 10_000, T0.plusSeconds(10));
        UUID second = capture(merchant, 5_000, T0.plusSeconds(20));
        UUID refund = refund(merchant, first, 3_000, T0.plusSeconds(30));
        long expected = captureNet(10_000) + captureNet(5_000) - refundNet(3_000);
        assertThat(liabilityBalance(merchant.getId())).isEqualTo(expected);

        CreateOutcome created = only(payoutService.createPayouts(T0.plusSeconds(60)), merchant);
        assertThat(created.result()).isEqualTo(CreateResult.CREATED);
        assertThat(created.amountCents()).isEqualTo(expected);
        assertThat(itemJournals(created.payoutId())).containsExactly(
                journalOf("PAYMENT_CAPTURE", first), journalOf("PAYMENT_CAPTURE", second), journalOf("PAYMENT_REFUND", refund));
        assertThat(jdbc.queryForList("SELECT amount_cents FROM payout_items WHERE payout_id = ? ORDER BY posted_at",
                Long.class, created.payoutId())).containsExactly(captureNet(10_000), captureNet(5_000), -refundNet(3_000));
        assertInvariants();
    }

    @Test
    void cutoffIsExclusiveAndLaterActivityWaitsForTheNextCycle() {
        Merchant merchant = merchant("Payout boundary");
        Instant cutoff = T0.plusSeconds(600);
        UUID before = capture(merchant, 2_000, cutoff.minusSeconds(1));
        UUID at = capture(merchant, 3_000, cutoff);

        CreateOutcome first = only(payoutService.createPayouts(cutoff), merchant);
        assertThat(itemJournals(first.payoutId())).containsExactly(journalOf("PAYMENT_CAPTURE", before));
        assertThat(liabilityBalance(merchant.getId())).isEqualTo(captureNet(3_000));
        assertInvariants();

        CreateOutcome next = only(payoutService.createPayouts(cutoff.plus(1, ChronoUnit.DAYS).minusSeconds(3600)), merchant);
        assertThat(next.result()).isEqualTo(CreateResult.CREATED);
        assertThat(itemJournals(next.payoutId())).containsExactly(journalOf("PAYMENT_CAPTURE", at));
        assertThat(liabilityBalance(merchant.getId())).isZero();
        assertInvariants();
    }

    @Test
    void refundAfterPayoutCarriesADeficitThatTheNextCaptureNets() {
        Merchant merchant = merchant("Payout deficit");
        UUID payment = capture(merchant, 10_000, T0.plusSeconds(10));
        Instant cycle1 = T0.plusSeconds(100);
        UUID payout1 = only(payoutService.createPayouts(cycle1), merchant).payoutId();
        payoutService.settle(cycle1, Set.of());

        // Full refund after the payout: the merchant's balance goes negative; refunds never check the balance.
        refund(merchant, payment, 10_000, T0.plusSeconds(200));
        // The capture was already paid out, so the whole refund share is a deficit.
        long deficit = -refundNet(10_000);
        assertThat(liabilityBalance(merchant.getId())).isEqualTo(deficit);

        Instant cycle2 = T0.plusSeconds(300);
        CreateOutcome carried = only(payoutService.createPayouts(cycle2), merchant);
        assertThat(carried.result()).isEqualTo(CreateResult.CARRIED_FORWARD);
        assertThat(carried.amountCents()).isEqualTo(deficit);
        assertThat(carried.payoutId()).isNull();
        assertThat(payoutCount()).isEqualTo(1);
        assertInvariants();

        UUID later = capture(merchant, 20_000, T0.plusSeconds(400));
        Instant cycle3 = T0.plusSeconds(500);
        CreateOutcome netted = only(payoutService.createPayouts(cycle3), merchant);
        assertThat(netted.result()).isEqualTo(CreateResult.CREATED);
        assertThat(netted.amountCents()).isEqualTo(captureNet(20_000) + deficit).isPositive();
        assertThat(netted.itemCount()).isEqualTo(2);
        assertThat(itemJournals(netted.payoutId())).doesNotContain(journalOf("PAYMENT_CAPTURE", payment))
                .contains(journalOf("PAYMENT_CAPTURE", later));
        assertThat(netted.payoutId()).isNotEqualTo(payout1);
        assertThat(liabilityBalance(merchant.getId())).isZero();
        assertInvariants();
    }

    @Test
    void aTotalOfExactlyZeroIsCarriedForwardToo() {
        Merchant merchant = merchant("Payout zero");
        UUID refunded = capture(merchant, 10_000, T0.plusSeconds(10));
        refund(merchant, refunded, 10_000, T0.plusSeconds(20)); // The fixed fee of 30 sen stays with the platform.
        capture(merchant, 62, T0.plusSeconds(30)); // Brings the merchant 30 sen after the fee of 32.
        assertThat(liabilityBalance(merchant.getId())).isZero();

        CreateOutcome carried = only(payoutService.createPayouts(T0.plusSeconds(100)), merchant);

        assertThat(carried.result()).isEqualTo(CreateResult.CARRIED_FORWARD);
        assertThat(carried.amountCents()).isZero();
        assertThat(carried.itemCount()).isEqualTo(3);
        assertThat(payoutCount()).isZero();
        assertInvariants();
    }

    @Test
    void failedPayoutReturnsTheMoneyAndTheNextCyclePaysItAgain() {
        Merchant merchant = merchant("Payout failure");
        capture(merchant, 8_000, T0.plusSeconds(10));
        long net = captureNet(8_000);
        Instant cycle1 = T0.plusSeconds(100);
        UUID payout = only(payoutService.createPayouts(cycle1), merchant).payoutId();

        assertThat(payoutService.settle(cycle1, Set.of(payout)))
                .singleElement().extracting(SettleOutcome::result).isEqualTo(SettleResult.FAILED);
        Map<String, Object> failed = payout(payout);
        assertThat(failed).containsEntry("status", "FAILED");
        assertThat(failed.get("failed_journal_id")).isNotNull();
        assertThat(failed.get("paid_journal_id")).isNull();
        assertThat(liabilityBalance(merchant.getId())).isEqualTo(net);
        assertThat(systemBalance(IN_TRANSIT)).isZero();
        assertInvariants();

        // Asking to fail or pay it again changes nothing: FAILED is terminal.
        assertThat(payoutService.settle(cycle1, Set.of(payout)))
                .singleElement().extracting(SettleOutcome::result).isEqualTo(SettleResult.ALREADY_FAILED);
        assertThat(payoutService.complete(payout, PayoutStatus.PAID).result()).isEqualTo(SettleResult.ALREADY_FAILED);

        // The returned money is an item of the next cycle (the return journal is re-dated like every fixture).
        UUID returnJournal = (UUID) failed.get("failed_journal_id");
        jdbc.update("UPDATE journals SET posted_at = ? WHERE id = ?", java.sql.Timestamp.from(T0.plusSeconds(200)), returnJournal);
        Instant cycle2 = T0.plusSeconds(300);
        CreateOutcome retry = only(payoutService.createPayouts(cycle2), merchant);
        assertThat(retry.result()).isEqualTo(CreateResult.CREATED);
        assertThat(retry.amountCents()).isEqualTo(net);
        assertThat(itemJournals(retry.payoutId())).containsExactly(returnJournal);
        payoutService.settle(cycle2, Set.of());
        assertThat(liabilityBalance(merchant.getId())).isZero();
        assertInvariants();
    }

    @Test
    void anOlderCutoffAfterANewerOnePaysOnlyLateItemsAndNothingTwice() {
        Merchant merchant = merchant("Payout late commit");
        UUID early = capture(merchant, 6_000, T0.plusSeconds(10));
        Instant newer = T0.plusSeconds(500);
        Instant older = T0.plusSeconds(100);
        CreateOutcome first = only(payoutService.createPayouts(newer), merchant);
        assertThat(itemJournals(first.payoutId())).containsExactly(journalOf("PAYMENT_CAPTURE", early));

        // Nothing unpaid before the older cutoff: no payout.
        assertThat(only(payoutService.createPayouts(older), merchant).result()).isEqualTo(CreateResult.NOTHING_DUE);

        // A journal dated before both cutoffs that committed after the newer run (a late commit) is paid once.
        UUID late = capture(merchant, 7_000, T0.plusSeconds(50));
        assertThat(only(payoutService.createPayouts(newer), merchant).result()).isEqualTo(CreateResult.EXISTING);
        CreateOutcome lateRun = only(payoutService.createPayouts(older), merchant);
        assertThat(lateRun.result()).isEqualTo(CreateResult.CREATED);
        assertThat(itemJournals(lateRun.payoutId())).containsExactly(journalOf("PAYMENT_CAPTURE", late));
        assertThat(only(payoutService.createPayouts(older), merchant).result()).isEqualTo(CreateResult.EXISTING);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT journal_id) = count(*) FROM payout_items", Boolean.class)).isTrue();
        assertInvariants();
    }

    @Test
    void merchantsAreIsolatedAndANonMyrLiabilityIsSkippedNotConverted() {
        Merchant a = merchant("Payout merchant A");
        Merchant b = merchant("Payout merchant B");
        Merchant historical = merchant("Payout historical USD");
        capture(a, 10_000, T0.plusSeconds(10));
        capture(b, 20_000, T0.plusSeconds(10));
        UUID usdAccount = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, merchant_id, account_number, account_name, account_type, currency) "
                + "VALUES (?, ?, ?, 'Historical USD liability', 'LIABILITY', 'USD')", usdAccount, historical.getId(),
                "2000-MERCHANT-" + historical.getId() + "-LIABILITY");

        List<CreateOutcome> outcomes = payoutService.createPayouts(T0.plusSeconds(60));
        assertThat(only(outcomes, a).amountCents()).isEqualTo(captureNet(10_000));
        assertThat(only(outcomes, b).amountCents()).isEqualTo(captureNet(20_000));
        assertThat(only(outcomes, historical).result()).isEqualTo(CreateResult.SKIPPED_NOT_MYR);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payout_items i JOIN payouts p ON p.id = i.payout_id "
                + "JOIN journals j ON j.id = i.journal_id WHERE j.merchant_id <> p.merchant_id", Long.class)).isZero();
        assertInvariants();
    }

    /** Only damaged or historical records look like this. Paying only the MYR lines would hide the others. */
    @Test
    void aMyrAccountWithALineInAnotherCurrencyIsSkippedAsAWhole() {
        Merchant merchant = merchant("Payout mixed currencies");
        capture(merchant, 10_000, T0.plusSeconds(10));
        UUID other = capture(merchant, 5_000, T0.plusSeconds(20));
        jdbc.update("UPDATE ledger_entries SET currency = 'USD' WHERE journal_id = ?", journalOf("PAYMENT_CAPTURE", other));

        CreateOutcome skipped = only(payoutService.createPayouts(T0.plusSeconds(100)), merchant);

        assertThat(skipped.result()).isEqualTo(CreateResult.SKIPPED_NOT_MYR);
        assertThat(payoutCount()).isZero();
    }

    /** The lock on the payout already prevents this. The ledger must not post a step twice without it either. */
    @Test
    void theLedgerPostsThePaidStepOnlyOnce() {
        Merchant merchant = merchant("Payout step twice");
        capture(merchant, 10_000, T0.plusSeconds(10));
        Instant cutoff = T0.plusSeconds(100);
        CreateOutcome created = only(payoutService.createPayouts(cutoff), merchant);
        payoutService.settle(cutoff, Set.of());

        var again = ledgerService.recordPayoutPaid(created.payoutId(), merchant, created.amountCents());

        assertThat(again.getId()).isEqualTo(payout(created.payoutId()).get("paid_journal_id"));
        assertThat(systemBalance(IN_TRANSIT)).isZero();
        assertInvariants();
    }

    private void setStatus(Merchant merchant, String status) {
        assertThat(jdbc.update("UPDATE merchants SET status = ? WHERE id = ?", status, merchant.getId())).isEqualTo(1);
    }

    @Test
    void nonActiveMerchantsAreHeldAndPaidInFullAfterReactivation() {
        Merchant suspended = merchant("Payout suspended");
        Merchant inactive = merchant("Payout inactive");
        Merchant active = merchant("Payout active neighbour");
        UUID heldCapture = capture(suspended, 10_000, T0.plusSeconds(10));
        capture(inactive, 7_000, T0.plusSeconds(10));
        capture(active, 5_000, T0.plusSeconds(10));
        setStatus(suspended, "SUSPENDED");
        setStatus(inactive, "INACTIVE");
        long inTransitBefore = systemBalance(IN_TRANSIT);

        Instant cycle1 = T0.plusSeconds(100);
        List<CreateOutcome> outcomes = payoutService.createPayouts(cycle1);
        for (Merchant held : List.of(suspended, inactive)) {
            CreateOutcome outcome = only(outcomes, held);
            assertThat(outcome.result()).isEqualTo(CreateResult.SKIPPED_NOT_ACTIVE);
            assertThat(outcome.payoutId()).isNull();
            assertThat(outcome.amountCents()).isNull();
            assertThat(outcome.itemCount()).isZero();
        }
        assertThat(only(outcomes, active).result()).isEqualTo(CreateResult.CREATED);
        assertThat(liabilityBalance(suspended.getId())).isEqualTo(captureNet(10_000));
        assertThat(liabilityBalance(inactive.getId())).isEqualTo(captureNet(7_000));
        assertThat(systemBalance(IN_TRANSIT)).isEqualTo(inTransitBefore + captureNet(5_000));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payouts WHERE merchant_id IN (?, ?)", Long.class,
                suspended.getId(), inactive.getId())).isZero();
        assertInvariants();
        // A re-run of the held cycle stays held and posts nothing.
        assertThat(only(payoutService.createPayouts(cycle1), suspended).result()).isEqualTo(CreateResult.SKIPPED_NOT_ACTIVE);
        assertThat(payoutCount()).isEqualTo(1);

        // Held across a second cycle: new activity joins the held balance. The fixture captures through the service,
        // which has no status gate (only the API layers block a non-ACTIVE merchant); it stands for activity that
        // still reaches the ledger while suspended, such as a late-committing capture.
        UUID laterCapture = capture(suspended, 4_000, T0.plusSeconds(200));
        Instant cycle2 = T0.plusSeconds(300);
        assertThat(only(payoutService.createPayouts(cycle2), suspended).result()).isEqualTo(CreateResult.SKIPPED_NOT_ACTIVE);

        // Reactivated: the next run pays everything held, in one payout.
        setStatus(suspended, "ACTIVE");
        Instant cycle3 = T0.plusSeconds(400);
        CreateOutcome released = only(payoutService.createPayouts(cycle3), suspended);
        assertThat(released.result()).isEqualTo(CreateResult.CREATED);
        assertThat(released.amountCents()).isEqualTo(captureNet(10_000) + captureNet(4_000));
        assertThat(itemJournals(released.payoutId())).containsExactly(
                journalOf("PAYMENT_CAPTURE", heldCapture), journalOf("PAYMENT_CAPTURE", laterCapture));
        assertThat(liabilityBalance(suspended.getId())).isZero();
        // The INACTIVE merchant is still held.
        assertThat(only(payoutService.createPayouts(cycle3), inactive).result()).isEqualTo(CreateResult.SKIPPED_NOT_ACTIVE);
        assertThat(liabilityBalance(inactive.getId())).isEqualTo(captureNet(7_000));
        assertInvariants();
    }

    @Test
    void aCycleCreatedBeforeASuspensionIsReportedAsExisting() {
        Merchant merchant = merchant("Payout existing then suspended");
        capture(merchant, 10_000, T0.plusSeconds(10));
        Instant cutoff = T0.plusSeconds(100);
        UUID payout = only(payoutService.createPayouts(cutoff), merchant).payoutId();
        setStatus(merchant, "SUSPENDED");

        CreateOutcome again = only(payoutService.createPayouts(cutoff), merchant);
        assertThat(again.result()).isEqualTo(CreateResult.EXISTING);
        assertThat(again.payoutId()).isEqualTo(payout);
        assertInvariants();
    }

    @Test
    void pendingPayoutsStillSettleAfterTheMerchantIsSuspended() {
        Merchant paidMerchant = merchant("Payout suspended then paid");
        Merchant failedMerchant = merchant("Payout suspended then failed");
        capture(paidMerchant, 10_000, T0.plusSeconds(10));
        capture(failedMerchant, 6_000, T0.plusSeconds(10));
        Instant cutoff = T0.plusSeconds(100);
        List<CreateOutcome> created = payoutService.createPayouts(cutoff);
        UUID toPay = only(created, paidMerchant).payoutId();
        UUID toFail = only(created, failedMerchant).payoutId();
        setStatus(paidMerchant, "SUSPENDED");
        setStatus(failedMerchant, "INACTIVE");

        List<SettleOutcome> settled = payoutService.settle(cutoff, Set.of(toFail));
        assertThat(settled).extracting(SettleOutcome::payoutId, SettleOutcome::result)
                .containsExactlyInAnyOrder(tuple(toPay, SettleResult.PAID), tuple(toFail, SettleResult.FAILED));
        assertThat(systemBalance(IN_TRANSIT)).isZero();
        assertThat(liabilityBalance(paidMerchant.getId())).isZero();
        // The failed return goes back to the held balance and is not paid while the merchant is not ACTIVE.
        assertThat(liabilityBalance(failedMerchant.getId())).isEqualTo(captureNet(6_000));
        UUID returnJournal = (UUID) payout(toFail).get("failed_journal_id");
        jdbc.update("UPDATE journals SET posted_at = ? WHERE id = ?", java.sql.Timestamp.from(T0.plusSeconds(200)), returnJournal);
        assertThat(only(payoutService.createPayouts(T0.plusSeconds(300)), failedMerchant).result())
                .isEqualTo(CreateResult.SKIPPED_NOT_ACTIVE);
        assertInvariants();

        // Reactivated: the held return is paid by the next run.
        setStatus(failedMerchant, "ACTIVE");
        CreateOutcome retry = only(payoutService.createPayouts(T0.plusSeconds(400)), failedMerchant);
        assertThat(retry.result()).isEqualTo(CreateResult.CREATED);
        assertThat(retry.amountCents()).isEqualTo(captureNet(6_000));
        assertThat(itemJournals(retry.payoutId())).containsExactly(returnJournal);
        assertThat(liabilityBalance(failedMerchant.getId())).isZero();
        assertInvariants();
    }

    @Test
    void invalidRequestsChangeNothing() {
        Merchant merchant = merchant("Payout validation");
        capture(merchant, 10_000, T0.plusSeconds(10));
        Instant cutoff = T0.plusSeconds(60);
        assertThatThrownBy(() -> payoutService.createPayouts(Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> payoutService.createPayouts(cutoff.plusMillis(1)))
                .isInstanceOf(IllegalArgumentException.class);
        UUID payout = only(payoutService.createPayouts(cutoff), merchant).payoutId();

        // A payout to fail that is not in the cycle rejects the whole settle before any change.
        assertThatThrownBy(() -> payoutService.settle(cutoff, Set.of(payout, UUID.randomUUID())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> payoutService.settle(cutoff.plusSeconds(1), Set.of(payout)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> payoutService.complete(payout, PayoutStatus.PENDING))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(payout(payout)).containsEntry("status", "PENDING");
        assertInvariants();
    }

    @Test
    void internalAccountingAuditFindsEveryServiceMadePayoutConsistent() throws Exception {
        Merchant merchant = merchant("Payout audit");
        // Microseconds, as real journals have: the item's copied posting time must match its journal exactly.
        UUID payment = capture(merchant, 10_000, T0.plusSeconds(10).plusNanos(123_456_000));
        refund(merchant, payment, 2_000, T0.plusSeconds(20));
        capture(merchant, 3_000, T0.plusSeconds(30));
        Instant cycle1 = T0.plusSeconds(100);
        UUID paid = only(payoutService.createPayouts(cycle1), merchant).payoutId();
        payoutService.settle(cycle1, Set.of());
        capture(merchant, 4_000, T0.plusSeconds(200));
        Instant cycle2 = T0.plusSeconds(300);
        UUID failed = only(payoutService.createPayouts(cycle2), merchant).payoutId();
        payoutService.settle(cycle2, Set.of(failed));
        // The returned money is paid again, together with a refund that makes one item negative.
        jdbc.update("UPDATE journals SET posted_at = ? WHERE source_type = 'SETTLEMENT'", java.sql.Timestamp.from(T0.plusSeconds(350)));
        refund(merchant, payment, 1_000, T0.plusSeconds(360));
        UUID pending = only(payoutService.createPayouts(T0.plusSeconds(380)), merchant).payoutId();
        assertThat(itemJournals(pending)).hasSize(2);
        // Date the last create journal inside the audit window too.
        jdbc.update("UPDATE journals SET posted_at = ? WHERE source_type = 'SETTLEMENT' AND source_id = ?",
                java.sql.Timestamp.from(T0.plusSeconds(400)), pending.toString());
        assertInvariants();

        JsonNode report;
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            report = new ObjectMapper().readTree(new InternalAccountingAudit().run(connection,
                    new AccountingAuditRequest(merchant.getId(), T0.minusSeconds(3600), T0.plusSeconds(3600)), "payout-test"));
        }
        int payouts = 0;
        int payoutJournals = 0;
        for (JsonNode observation : report.path("observations")) {
            assertThat(observation.path("classification").asText()).as(observation.toString()).isEqualTo("CONSISTENT");
            if (observation.path("kind").asText().equals("PAYOUT")) {
                payouts++;
            }
            if (observation.path("evidence").path("sourceType").asText().equals("SETTLEMENT")) {
                payoutJournals++;
            }
        }
        assertThat(payouts).as("the PAID, the FAILED and the PENDING payout").isEqualTo(3);
        assertThat(payoutJournals).as("create+paid, create+failed and create journals").isEqualTo(5);
        assertThat(paid).isNotEqualTo(failed);
    }
}
