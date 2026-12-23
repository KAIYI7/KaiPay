package com.lky.kaipay.ledger.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.common.exception.DatabaseIntegrityClassifier;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.ledger.audit.AccountingAuditRequest;
import com.lky.kaipay.ledger.audit.InternalAccountingAudit;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.payout.AbstractPayoutIntegrationTest;
import com.lky.kaipay.payout.domain.PayoutStatus;
import com.lky.kaipay.refund.api.dto.CreateRefundRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Transactions that need the same missing ledger account at the same moment. A test connection inserts the account
 * and keeps it uncommitted until PostgreSQL shows every operation waiting for it, so each of them has already looked
 * the account up and found nothing. Then the insert is rolled back and they compete to create it. No sleeps decide an
 * outcome.
 */
class FirstAccountUseIntegrationTest extends AbstractPayoutIntegrationTest {

    private static final String REVENUE = "4000-PLATFORM-FEE-REVENUE";

    private ExecutorService pool;

    @BeforeEach
    void startPool() {
        pool = Executors.newFixedThreadPool(8);
    }

    @AfterEach
    void stopPool() throws InterruptedException {
        pool.shutdownNow();
        // Blocked JDBC calls ignore interrupts: let competitors finish before the base class cleans up.
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }

    @ParameterizedTest(name = "platform accounts exist already: {0}")
    @ValueSource(booleans = {false, true})
    void twoFirstCapturesForOneMerchantShareItsAccounts(boolean platformAccountsExist) throws Exception {
        Merchant merchant = merchant("First captures");
        if (platformAccountsExist) {
            captureUndated(merchant("Earlier merchant"), 2_000);
        }
        long accountsBefore = accounts().size();
        UUID one = authorized(merchant, 10_000);
        UUID two = authorized(merchant, 5_000);

        compete(platformAccountsExist ? payable(merchant) : RECEIVABLE, List.of(capture(merchant, one), capture(merchant, two)));

        assertThat(accounts()).contains(RECEIVABLE, payable(merchant), REVENUE).hasSize((int) accountsBefore + (platformAccountsExist ? 1 : 3));
        assertOneJournalEach("PAYMENT_CAPTURE", one, two);
        assertThat(liabilityBalance(merchant.getId())).isEqualTo(captureNet(10_000) + captureNet(5_000));
        assertInvariants();
        assertCleanAudit(merchant, 2);
    }

    @Test
    void firstCapturesForDifferentMerchantsShareThePlatformAccounts() throws Exception {
        List<Merchant> merchants = new ArrayList<>();
        List<UUID> payments = new ArrayList<>();
        List<Callable<Object>> captures = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Merchant merchant = merchant("First capture " + i);
            merchants.add(merchant);
            for (long amount : new long[]{10_000, 5_000}) {
                UUID payment = authorized(merchant, amount);
                payments.add(payment);
                captures.add(capture(merchant, payment));
            }
        }

        compete(RECEIVABLE, captures);

        List<String> expected = new ArrayList<>(List.of(RECEIVABLE, REVENUE));
        merchants.forEach(merchant -> expected.add(payable(merchant)));
        assertThat(accounts()).containsExactlyInAnyOrderElementsOf(expected);
        assertOneJournalEach("PAYMENT_CAPTURE", payments.toArray(UUID[]::new));
        assertThat(systemBalance(RECEIVABLE)).isEqualTo(-4 * 15_000);
        assertInvariants();
        for (Merchant merchant : merchants) {
            assertThat(liabilityBalance(merchant.getId())).isEqualTo(captureNet(10_000) + captureNet(5_000));
            assertCleanAudit(merchant, 2);
        }
    }

    @Test
    void aCaptureAndARefundShareTheirFirstAccounts() throws Exception {
        Merchant merchant = merchant("Capture against refund");
        UUID captured = captureUndated(merchant, 10_000);
        hideAccount(RECEIVABLE);
        hideAccount(payable(merchant));
        hideAccount(REVENUE);
        UUID payment = authorized(merchant, 5_000);

        List<Object> results = compete(RECEIVABLE, List.of(capture(merchant, payment),
                refund(merchant, captured, "ref-first-" + UUID.randomUUID())));

        restoreHiddenAccounts();
        assertThat(accounts()).containsExactlyInAnyOrder(RECEIVABLE, payable(merchant), REVENUE);
        assertOneJournalEach("PAYMENT_CAPTURE", captured, payment);
        assertOneJournalEach("PAYMENT_REFUND", (UUID) results.get(1));
        assertThat(liabilityBalance(merchant.getId())).isEqualTo(captureNet(10_000) + captureNet(5_000) - refundNet(4_000));
        assertInvariants();
        assertCleanAudit(merchant, 3);
    }

    @Test
    void oneRefundKeyUsedForTwoPaymentsStillAnswersAConflict() throws Exception {
        Merchant merchant = merchant("One refund key");
        List<UUID> captured = List.of(captureUndated(merchant, 10_000), captureUndated(merchant, 5_000));
        hideAccount(RECEIVABLE);
        hideAccount(payable(merchant));
        hideAccount(REVENUE);
        String key = "ref-first-" + UUID.randomUUID();

        // One refund waits for the missing account, the other for the first one's key.
        List<Future<Object>> refunds = startAgainstMissing(RECEIVABLE, captured.stream().map(payment -> refund(merchant, payment, key)).toList());

        List<Throwable> refused = new ArrayList<>();
        for (Future<Object> refund : refunds) {
            Throwable failure = catchThrowable(() -> refund.get(15, TimeUnit.SECONDS));
            if (failure != null) {
                refused.add(failure.getCause());
            }
        }
        assertThat(refused).hasSize(1);
        // The API answers 409 only for this exception type with this classification; anything else is a 500.
        assertThat(refused.getFirst()).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(DatabaseIntegrityClassifier.isIdempotencyConflict(refused.getFirst())).isTrue();
        assertThat(accounts()).contains(RECEIVABLE, payable(merchant), REVENUE);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM journals WHERE source_type = 'PAYMENT_REFUND'", Long.class)).isEqualTo(1);
        restoreHiddenAccounts();
        assertInvariants();
        assertCleanAudit(merchant, 3);
    }

    @Test
    void aCaptureAndAPayoutShareTheirFirstAccount() throws Exception {
        Merchant paid = merchant("Payout against capture");
        capture(paid, 10_000, T0.plusSeconds(10));
        UUID payout = payoutService.createForMerchant(paid.getId(), T0.plusSeconds(100)).payoutId();
        hideAccount(RECEIVABLE);
        Merchant capturing = merchant("Capture against payout");
        UUID payment = authorized(capturing, 5_000);

        compete(RECEIVABLE, List.of(capture(capturing, payment), () -> payoutService.complete(payout, PayoutStatus.PAID)));

        restoreHiddenAccounts();
        assertThat(accounts()).containsExactlyInAnyOrder(RECEIVABLE, REVENUE, IN_TRANSIT, payable(paid), payable(capturing));
        assertOneJournalEach("PAYMENT_CAPTURE", payment);
        assertThat(payout(payout).get("status")).isEqualTo("PAID");
        assertThat(systemBalance(RECEIVABLE)).isEqualTo(captureNet(10_000) - 10_000 - 5_000);
        assertInvariants(); // Also: exactly one create and one paid journal for the payout.
        assertCleanAudit(paid, 3);
        assertCleanAudit(capturing, 1);
    }

    @ParameterizedTest(name = "platform account: {0}")
    @ValueSource(booleans = {true, false})
    void anAccountCreatedMeanwhileInAnotherCurrencyIsRefused(boolean platformAccount) throws Exception {
        Merchant merchant = merchant("Other currency");
        UUID payment = authorized(merchant, 10_000);

        List<Future<Object>> captures;
        try (Connection creator = insertUncommitted(platformAccount ? RECEIVABLE : payable(merchant),
                platformAccount ? null : merchant.getId(), platformAccount ? "ASSET" : "LIABILITY", "USD")) {
            captures = start(List.of(capture(merchant, payment)));
            awaitLockWaiters(1, creator, captures);
            creator.commit();
        }

        Throwable refusal = catchThrowable(() -> captures.getFirst().get(15, TimeUnit.SECONDS)).getCause();
        assertThat(refusal).isInstanceOf(InvalidRequestException.class);
        assertThat(((InvalidRequestException) refusal).code()).isEqualTo(ErrorCode.ACCOUNT_CURRENCY_CONFLICT);
        assertThat(accounts()).as("nothing the refused capture created remains").hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM journals", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, payment)).isEqualTo("AUTHORIZED");
    }

    private Callable<Object> capture(Merchant merchant, UUID payment) {
        return () -> paymentService.capturePayment(merchant.getId(), payment, "cap-first-" + UUID.randomUUID()).getId();
    }

    private Callable<Object> refund(Merchant merchant, UUID payment, String key) {
        return () -> refundService.createRefund(merchant.getId(), payment, key,
                CreateRefundRequest.builder().amountCents(4_000L).reason("First use").build()).getId();
    }

    /** Runs the operations at once, all of them needing the missing account. Every one must succeed. */
    private List<Object> compete(String accountNumber, List<Callable<Object>> operations) throws Exception {
        List<Object> results = new ArrayList<>();
        for (Future<Object> operation : startAgainstMissing(accountNumber, operations)) {
            results.add(operation.get(15, TimeUnit.SECONDS));
        }
        return results;
    }

    /** Lets the operations go on, with the account still missing, once all of them are seen waiting. */
    private List<Future<Object>> startAgainstMissing(String accountNumber, List<Callable<Object>> operations) throws Exception {
        try (Connection creator = insertUncommitted(accountNumber, null, "ASSET", "MYR")) {
            List<Future<Object>> running = start(operations);
            awaitLockWaiters(operations.size(), creator, running);
            creator.rollback();
            return running;
        }
    }

    private List<Future<Object>> start(List<Callable<Object>> operations) {
        return operations.stream().map(pool::submit).toList();
    }

    private static Connection insertUncommitted(String accountNumber, UUID merchant, String type, String currency) throws SQLException {
        Connection creator = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        creator.setAutoCommit(false);
        try (var insert = creator.prepareStatement("INSERT INTO accounts (merchant_id, account_number, account_name, account_type, currency) "
                + "VALUES (?, ?, 'Created by the test', ?, ?)")) {
            insert.setObject(1, merchant);
            insert.setString(2, accountNumber);
            insert.setString(3, type);
            insert.setString(4, currency);
            insert.executeUpdate();
        }
        return creator;
    }

    private static String payable(Merchant merchant) {
        return "2000-MERCHANT-" + merchant.getId() + "-LIABILITY";
    }

    private List<String> accounts() {
        return jdbc.queryForList("SELECT account_number FROM accounts", String.class);
    }

    /**
     * Makes an account that has entries missing for the services. In real use a refund or payout always follows a
     * capture that created these accounts; this is the only way to let them need one that does not exist.
     */
    private void hideAccount(String accountNumber) {
        assertThat(jdbc.update("UPDATE accounts SET account_number = 'OLD-' || account_number, merchant_id = NULL WHERE account_number = ?",
                accountNumber)).isEqualTo(1);
    }

    /** Moves the hidden accounts' entries to the accounts that the operations created, which makes the ledger whole. */
    private void restoreHiddenAccounts() {
        jdbc.update("UPDATE ledger_entries e SET account_id = created.id FROM accounts hidden "
                + "JOIN accounts created ON hidden.account_number = 'OLD-' || created.account_number WHERE e.account_id = hidden.id");
        jdbc.update("DELETE FROM accounts WHERE account_number LIKE 'OLD-%'");
    }

    private void assertOneJournalEach(String sourceType, UUID... sources) {
        for (UUID source : sources) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM journals WHERE source_type = ? AND source_id = ?",
                    Long.class, sourceType, source.toString())).as("%s journals of %s", sourceType, source).isEqualTo(1);
        }
    }

    private void assertCleanAudit(Merchant merchant, int expectedJournals) throws Exception {
        // Into the audited interval, clear of any difference between the clocks of this JVM and the database. A payout
        // item repeats the date of its journal, so journals that were paid out keep theirs.
        jdbc.update("UPDATE journals SET posted_at = ? WHERE merchant_id = ? AND id NOT IN (SELECT journal_id FROM payout_items)",
                Timestamp.from(T0), merchant.getId());
        JsonNode report;
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            report = new ObjectMapper().readTree(new InternalAccountingAudit().run(connection,
                    new AccountingAuditRequest(merchant.getId(), T0.minusSeconds(60), T0.plusSeconds(60)), "first-use-test"));
        }
        int journals = 0;
        for (JsonNode observation : report.path("observations")) {
            assertThat(observation.path("classification").asText()).as(observation.toString()).isEqualTo("CONSISTENT");
            if (observation.path("kind").asText().equals("JOURNAL")) {
                journals++;
            }
        }
        assertThat(journals).as("audited journals").isEqualTo(expectedJournals);
    }
}
