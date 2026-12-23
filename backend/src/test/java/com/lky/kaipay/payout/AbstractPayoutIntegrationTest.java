package com.lky.kaipay.payout;

import com.lky.kaipay.AbstractPostgresIntegrationTest;
import com.lky.kaipay.customer.domain.Customer;
import com.lky.kaipay.customer.repository.CustomerRepository;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.merchant.domain.MerchantStatus;
import com.lky.kaipay.merchant.repository.MerchantRepository;
import com.lky.kaipay.payment.domain.Payment;
import com.lky.kaipay.payment.domain.PaymentStatus;
import com.lky.kaipay.payment.repository.PaymentRepository;
import com.lky.kaipay.payment.service.PaymentService;
import com.lky.kaipay.payout.service.PayoutService;
import com.lky.kaipay.refund.api.dto.CreateRefundRequest;
import com.lky.kaipay.refund.service.RefundService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

/** Real PostgreSQL fixtures for payouts: captures and refunds go through the existing services. */
public abstract class AbstractPayoutIntegrationTest extends AbstractPostgresIntegrationTest {

    protected static final String IN_TRANSIT = "2100-PAYOUTS-IN-TRANSIT";
    protected static final String RECEIVABLE = "1000-CUSTOMER-RECEIVABLE";

    /** A whole-second base time a day ago: journals are re-dated around it so cutoffs are in the past. */
    protected static final Instant T0 = Instant.now().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);

    @Autowired protected PayoutService payoutService;
    @Autowired protected PaymentService paymentService;
    @Autowired protected RefundService refundService;
    @Autowired protected PaymentRepository paymentRepository;
    @Autowired protected MerchantRepository merchantRepository;
    @Autowired protected CustomerRepository customerRepository;
    @Autowired protected JdbcTemplate jdbc;

    private final List<UUID> merchants = new ArrayList<>();

    @BeforeEach
    void cleanBefore() {
        cleanup();
    }

    @AfterEach
    void cleanAfter() {
        cleanup();
    }

    /** Payout rows reference journals and merchants; other test classes delete those, so nothing may remain. */
    protected void cleanup() {
        jdbc.update("DELETE FROM payout_items");
        jdbc.update("DELETE FROM payouts");
        jdbc.update("DELETE FROM refunds");
        jdbc.update("DELETE FROM ledger_entries");
        jdbc.update("DELETE FROM journals");
        jdbc.update("DELETE FROM accounts");
        jdbc.update("DELETE FROM payment_events_outbox");
        for (UUID merchant : merchants) {
            jdbc.update("DELETE FROM merchant_webhook_attempts WHERE delivery_id IN "
                    + "(SELECT id FROM merchant_webhook_deliveries WHERE merchant_id = ?)", merchant);
            jdbc.update("DELETE FROM merchant_webhook_deliveries WHERE merchant_id = ?", merchant);
            jdbc.update("DELETE FROM idempotency_records WHERE merchant_id = ?", merchant);
            jdbc.update("DELETE FROM payments WHERE merchant_id = ?", merchant);
            jdbc.update("DELETE FROM customers WHERE merchant_id = ?", merchant);
            jdbc.update("DELETE FROM merchants WHERE id = ?", merchant);
        }
        merchants.clear();
    }

    protected Merchant merchant(String name) {
        Merchant merchant = merchantRepository.save(Merchant.builder()
                .name(name)
                .apiKeyHash("hash_payout_" + UUID.randomUUID())
                .status(MerchantStatus.ACTIVE)
                .build());
        merchants.add(merchant.getId());
        return merchant;
    }

    /** Captures a new payment through PaymentService and dates its capture journal. Returns the payment id. */
    protected UUID capture(Merchant merchant, long amountCents, Instant postedAt) {
        UUID payment = captureUndated(merchant, amountCents);
        date("PAYMENT_CAPTURE", payment, postedAt);
        return payment;
    }

    protected UUID captureUndated(Merchant merchant, long amountCents) {
        UUID payment = authorized(merchant, amountCents);
        paymentService.capturePayment(merchant.getId(), payment, "cap-payout-" + UUID.randomUUID());
        return payment;
    }

    /** A new AUTHORIZED payment, ready to capture. Returns the payment id. */
    protected UUID authorized(Merchant merchant, long amountCents) {
        Customer customer = customerRepository.save(Customer.builder()
                .merchant(merchant)
                .email("payout_" + UUID.randomUUID() + "@example.com")
                .fullName("Payout Customer")
                .build());
        Payment payment = paymentRepository.save(Payment.builder()
                .merchant(merchant)
                .customer(customer)
                .amountCents(amountCents)
                .currency("MYR")
                .status(PaymentStatus.AUTHORIZED)
                .gatewayReference("AUTH-PAYOUT-" + UUID.randomUUID().toString().substring(0, 8))
                .idempotencyKey("pay_payout_" + UUID.randomUUID())
                .build());
        return payment.getId();
    }

    /** Refunds through RefundService and dates its journal. Returns the refund id. */
    protected UUID refund(Merchant merchant, UUID payment, long amountCents, Instant postedAt) {
        UUID refund = refundService.createRefund(merchant.getId(), payment, "ref-payout-" + UUID.randomUUID(),
                CreateRefundRequest.builder().amountCents(amountCents).reason("Payout test").build()).getId();
        date("PAYMENT_REFUND", refund, postedAt);
        return refund;
    }

    protected void date(String sourceType, UUID sourceId, Instant postedAt) {
        assertThat(jdbc.update("UPDATE journals SET posted_at = ? WHERE source_type = ? AND source_id = ?",
                java.sql.Timestamp.from(postedAt), sourceType, sourceId.toString())).isEqualTo(1);
    }

    protected UUID journalOf(String sourceType, UUID sourceId) {
        return jdbc.queryForObject("SELECT id FROM journals WHERE source_type = ? AND source_id = ?",
                UUID.class, sourceType, sourceId.toString());
    }

    /** Net merchant share of a capture: gross minus min(gross, round(gross * 0.029) + 30). */
    protected static long captureNet(long gross) {
        return gross - Math.min(gross, Math.round(gross * 0.029) + 30);
    }

    /** Merchant share debited by a refund: amount minus round(amount * 0.029). */
    protected static long refundNet(long amount) {
        return amount - Math.min(amount, Math.round(amount * 0.029));
    }

    protected long liabilityBalance(UUID merchantId) {
        return balance("SELECT id FROM accounts WHERE merchant_id = ? AND account_type = 'LIABILITY'", merchantId);
    }

    protected long systemBalance(String accountNumber) {
        return balance("SELECT id FROM accounts WHERE account_number = ?", accountNumber);
    }

    private long balance(String accountQuery, Object key) {
        List<UUID> ids = jdbc.queryForList(accountQuery, UUID.class, key);
        if (ids.isEmpty()) {
            return 0L;
        }
        return jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN entry_type = 'CREDIT' THEN amount_cents ELSE -amount_cents END), 0) "
                + "FROM ledger_entries WHERE account_id = ?", Long.class, ids.getFirst());
    }

    protected Map<String, Object> payout(UUID payoutId) {
        return jdbc.queryForMap("SELECT * FROM payouts WHERE id = ?", payoutId);
    }

    protected List<UUID> itemJournals(UUID payoutId) {
        return jdbc.queryForList("SELECT journal_id FROM payout_items WHERE payout_id = ? ORDER BY posted_at, journal_id",
                UUID.class, payoutId);
    }

    protected long payoutCount() {
        return jdbc.queryForObject("SELECT count(*) FROM payouts", Long.class);
    }

    protected static int backendPid(Connection connection) throws Exception {
        try (var statement = connection.createStatement(); var result = statement.executeQuery("SELECT pg_backend_pid()")) {
            result.next();
            return result.getInt(1);
        }
    }

    /** Backends waiting on this one, directly or behind another waiter (row-lock waiters queue on each other). */
    protected long blockedBy(int pid) {
        return jdbc.queryForObject("WITH RECURSIVE waiting(pid) AS ("
                + " SELECT a.pid FROM pg_stat_activity a WHERE ? = ANY (pg_blocking_pids(a.pid))"
                + " UNION SELECT a.pid FROM pg_stat_activity a JOIN waiting w ON w.pid = ANY (pg_blocking_pids(a.pid))"
                + ") SELECT count(*) FROM waiting", Long.class, pid);
    }

    /** Waits, bounded, until the given number of backends are blocked by the holder's connection. */
    protected void awaitLockWaiters(int expected, Connection holder, List<? extends Future<?>> competitors) throws Exception {
        int holderPid = backendPid(holder);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (blockedBy(holderPid) >= expected) {
                return;
            }
            for (Future<?> competitor : competitors) {
                assertThat(competitor.isDone()).as("a competitor finished without waiting for the held lock").isFalse();
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        throw new AssertionError("Competitors never blocked on the held lock");
    }

    /**
     * The payout invariants, computed in SQL independently of the service's selection query:
     * every journal balances; each merchant's liability balance equals the sum of its unpaid items; in-transit
     * equals the sum of PENDING payouts; each payout equals the sum of its items and its create journal; and each
     * payout has exactly the SETTLEMENT journals its status implies.
     */
    protected void assertInvariants() {
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM (SELECT journal_id FROM ledger_entries GROUP BY journal_id
                HAVING SUM(CASE WHEN entry_type = 'DEBIT' THEN amount_cents ELSE 0 END)
                    <> SUM(CASE WHEN entry_type = 'CREDIT' THEN amount_cents ELSE 0 END)) unbalanced
                """, Long.class)).as("unbalanced journals").isZero();

        List<Map<String, Object>> liabilities = jdbc.queryForList(
                "SELECT id, merchant_id FROM accounts WHERE merchant_id IS NOT NULL AND account_type = 'LIABILITY'");
        for (Map<String, Object> account : liabilities) {
            long balance = liabilityBalance((UUID) account.get("merchant_id"));
            long unpaid = jdbc.queryForObject("""
                    SELECT COALESCE(SUM(CASE WHEN e.entry_type = 'CREDIT' THEN e.amount_cents ELSE -e.amount_cents END), 0)
                    FROM ledger_entries e
                    WHERE e.account_id = ?
                      AND NOT EXISTS (SELECT 1 FROM payout_items i WHERE i.journal_id = e.journal_id)
                      AND NOT EXISTS (SELECT 1 FROM payouts p WHERE p.create_journal_id = e.journal_id)
                    """, Long.class, account.get("id"));
            assertThat(balance).as("liability balance = sum of unpaid items").isEqualTo(unpaid);
        }

        long pending = jdbc.queryForObject("SELECT COALESCE(SUM(amount_cents), 0) FROM payouts WHERE status = 'PENDING'", Long.class);
        assertThat(systemBalance(IN_TRANSIT)).as("in-transit = sum of PENDING payouts").isEqualTo(pending);

        for (Map<String, Object> payout : jdbc.queryForList("SELECT * FROM payouts")) {
            UUID id = (UUID) payout.get("id");
            long amount = ((Number) payout.get("amount_cents")).longValue();
            assertThat(jdbc.queryForObject("SELECT COALESCE(SUM(amount_cents), 0) FROM payout_items WHERE payout_id = ?", Long.class, id))
                    .as("payout = sum of its items").isEqualTo(amount);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM payout_items WHERE payout_id = ?", Integer.class, id))
                    .isEqualTo(((Number) payout.get("item_count")).intValue());
            assertThat(jdbc.queryForObject("""
                    SELECT SUM(e.amount_cents) FROM ledger_entries e JOIN accounts a ON a.id = e.account_id
                    WHERE e.journal_id = ? AND e.entry_type = 'DEBIT' AND a.merchant_id = ? AND a.account_type = 'LIABILITY'
                    """, Long.class, payout.get("create_journal_id"), payout.get("merchant_id")))
                    .as("create journal debits the merchant by the payout amount").isEqualTo(amount);
            int expectedJournals = "PENDING".equals(payout.get("status")) ? 1 : 2;
            assertThat(jdbc.queryForObject("SELECT count(*) FROM journals WHERE source_type = 'SETTLEMENT' AND source_id = ?",
                    Integer.class, id.toString())).as("SETTLEMENT journals for payout").isEqualTo(expectedJournals);
        }
    }
}
