package com.lky.kaipay.payout;

import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.payout.domain.PayoutStatus;
import com.lky.kaipay.payout.service.PayoutService.CreateOutcome;
import com.lky.kaipay.payout.service.PayoutService.CreateResult;
import com.lky.kaipay.payout.service.PayoutService.SettleOutcome;
import com.lky.kaipay.payout.service.PayoutService.SettleResult;
import com.lky.kaipay.refund.api.dto.CreateRefundRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Coordinated races: a test connection holds the contended row lock until every competitor is observed waiting on
 * it in pg_stat_activity, so the operations really overlap. No sleeps decide the outcome; both results are collected.
 */
class PayoutConcurrencyIntegrationTest extends AbstractPayoutIntegrationTest {

    @Autowired private PlatformTransactionManager transactionManager;

    private ExecutorService pool;

    @BeforeEach
    void startPool() {
        pool = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void stopPool() throws InterruptedException {
        pool.shutdownNow();
        // Blocked JDBC calls ignore interrupts: let competitors finish before the base class cleans up.
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }

    private Connection holdLock(String lockingQuery, UUID id) throws Exception {
        Connection holder = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        holder.setAutoCommit(false);
        try (var statement = holder.prepareStatement(lockingQuery)) {
            statement.setObject(1, id);
            statement.execute();
        }
        return holder;
    }

    private static int backendPid(Connection connection) throws Exception {
        try (var statement = connection.createStatement(); var result = statement.executeQuery("SELECT pg_backend_pid()")) {
            result.next();
            return result.getInt(1);
        }
    }

    /** Backends waiting on this one, directly or behind another waiter (row-lock waiters queue on each other). */
    private long blockedBy(int pid) {
        return jdbc.queryForObject("WITH RECURSIVE waiting(pid) AS ("
                + " SELECT a.pid FROM pg_stat_activity a WHERE ? = ANY (pg_blocking_pids(a.pid))"
                + " UNION SELECT a.pid FROM pg_stat_activity a JOIN waiting w ON w.pid = ANY (pg_blocking_pids(a.pid))"
                + ") SELECT count(*) FROM waiting", Long.class, pid);
    }

    /** Waits, bounded, until the given number of backends are blocked by the holder's connection. */
    private void awaitLockWaiters(int expected, Connection holder, List<? extends Future<?>> competitors) throws Exception {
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

    private UUID liabilityAccount(Merchant merchant) {
        return jdbc.queryForObject("SELECT id FROM accounts WHERE merchant_id = ? AND account_type = 'LIABILITY'",
                UUID.class, merchant.getId());
    }

    @Test
    void twoRunsOfOneCycleForOneMerchantCreateOnePayout() throws Exception {
        Merchant merchant = merchant("Race same cycle");
        capture(merchant, 10_000, T0.plusSeconds(10));
        capture(merchant, 5_000, T0.plusSeconds(20));
        payoutService.createPayouts(T0.minusSeconds(3600)); // provisions the in-transit account; nothing due yet
        Instant cutoff = T0.plusSeconds(100);

        List<Future<CreateOutcome>> runs;
        try (Connection holder = holdLock("SELECT 1 FROM accounts WHERE id = ? FOR UPDATE", liabilityAccount(merchant))) {
            Callable<CreateOutcome> run = () -> payoutService.createForMerchant(merchant.getId(), cutoff);
            runs = List.of(pool.submit(run), pool.submit(run));
            awaitLockWaiters(2, holder, runs);
            holder.commit();
        }
        List<CreateResult> results = List.of(runs.get(0).get(15, TimeUnit.SECONDS).result(), runs.get(1).get(15, TimeUnit.SECONDS).result());
        assertThat(results).containsExactlyInAnyOrder(CreateResult.CREATED, CreateResult.EXISTING);
        assertThat(runs.get(0).get().payoutId()).isEqualTo(runs.get(1).get().payoutId());
        assertThat(payoutCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payout_items", Long.class)).isEqualTo(2);
        assertInvariants();
    }

    @Test
    void twoCyclesRacingForOneMerchantPayEachItemOnce() throws Exception {
        Merchant merchant = merchant("Race two cycles");
        UUID early = capture(merchant, 10_000, T0.plusSeconds(10));
        UUID middle = capture(merchant, 5_000, T0.plusSeconds(150));
        payoutService.createPayouts(T0.minusSeconds(3600));
        Instant older = T0.plusSeconds(100);
        Instant newer = T0.plusSeconds(200);

        List<Future<CreateOutcome>> runs;
        try (Connection holder = holdLock("SELECT 1 FROM accounts WHERE id = ? FOR UPDATE", liabilityAccount(merchant))) {
            runs = List.of(pool.submit(() -> payoutService.createForMerchant(merchant.getId(), older)),
                    pool.submit(() -> payoutService.createForMerchant(merchant.getId(), newer)));
            awaitLockWaiters(2, holder, runs);
            holder.commit();
        }
        CreateOutcome olderRun = runs.get(0).get(15, TimeUnit.SECONDS);
        CreateOutcome newerRun = runs.get(1).get(15, TimeUnit.SECONDS);
        // Either order is valid: older first pays one item each; newer first pays both and leaves the older empty.
        if (olderRun.result() == CreateResult.CREATED) {
            assertThat(itemJournals(olderRun.payoutId())).containsExactly(journalOf("PAYMENT_CAPTURE", early));
            assertThat(itemJournals(newerRun.payoutId())).containsExactly(journalOf("PAYMENT_CAPTURE", middle));
        } else {
            assertThat(olderRun.result()).isEqualTo(CreateResult.NOTHING_DUE);
            assertThat(itemJournals(newerRun.payoutId())).containsExactly(
                    journalOf("PAYMENT_CAPTURE", early), journalOf("PAYMENT_CAPTURE", middle));
        }
        assertThat(liabilityBalance(merchant.getId())).isZero();
        assertInvariants();
    }

    @ParameterizedTest
    @ValueSource(strings = {"PAID", "FAILED"})
    void twoCompletionsOfOnePayoutPostExactlyOneTerminalJournal(String second) throws Exception {
        Merchant merchant = merchant("Race completion " + second);
        capture(merchant, 10_000, T0.plusSeconds(10));
        Instant cutoff = T0.plusSeconds(100);
        UUID payout = payoutService.createForMerchant(merchant.getId(), cutoff).payoutId();
        PayoutStatus secondTarget = PayoutStatus.valueOf(second);

        List<Future<SettleOutcome>> completions;
        try (Connection holder = holdLock("SELECT 1 FROM payouts WHERE id = ? FOR UPDATE", payout)) {
            completions = List.of(pool.submit(() -> payoutService.complete(payout, PayoutStatus.PAID)),
                    pool.submit(() -> payoutService.complete(payout, secondTarget)));
            awaitLockWaiters(2, holder, completions);
            holder.commit();
        }
        SettleResult a = completions.get(0).get(15, TimeUnit.SECONDS).result();
        SettleResult b = completions.get(1).get(15, TimeUnit.SECONDS).result();
        String status = (String) payout(payout).get("status");
        SettleResult won = SettleResult.valueOf(status);
        SettleResult lost = status.equals("PAID") ? SettleResult.ALREADY_PAID : SettleResult.ALREADY_FAILED;
        assertThat(List.of(a, b)).containsExactlyInAnyOrder(won, lost);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM journals WHERE source_type = 'SETTLEMENT' AND source_id = ?",
                Long.class, payout.toString())).isEqualTo(2);
        assertInvariants();
    }

    @Test
    void concurrentRunsThatBothCreateTheInTransitAccountRetryAndSucceed() throws Exception {
        Merchant merchant = merchant("Race in-transit account");
        capture(merchant, 10_000, T0.plusSeconds(10));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts WHERE account_number = ?", Long.class, IN_TRANSIT)).isZero();

        // The holder's uncommitted insert makes both runs' inserts of the same account number wait on the unique index.
        List<Future<CreateOutcome>> runs;
        try (Connection holder = holdLock("INSERT INTO accounts (id, account_number, account_name, account_type, currency) "
                + "VALUES (?, '2100-PAYOUTS-IN-TRANSIT', 'Payouts In Transit', 'LIABILITY', 'MYR')", UUID.randomUUID())) {
            runs = List.of(pool.submit(() -> payoutService.createForMerchant(merchant.getId(), T0.plusSeconds(100))),
                    pool.submit(() -> payoutService.createForMerchant(merchant.getId(), T0.plusSeconds(100))));
            awaitLockWaiters(2, holder, runs);
            holder.commit();
        }
        List<CreateResult> results = List.of(runs.get(0).get(15, TimeUnit.SECONDS).result(), runs.get(1).get(15, TimeUnit.SECONDS).result());
        assertThat(results).containsExactlyInAnyOrder(CreateResult.CREATED, CreateResult.EXISTING);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts WHERE account_number = ?", Long.class, IN_TRANSIT)).isEqualTo(1);
        assertInvariants();
    }

    /**
     * A capture or refund whose journal is dated before the cutoff but has not committed when the payout runs. The
     * item must land in the next payout, never both, never lost, with no deadlock and no waiting.
     */
    @ParameterizedTest
    @ValueSource(strings = {"PAYMENT_CAPTURE", "PAYMENT_REFUND"})
    void aPayoutRacingAnUncommittedCaptureOrRefundPaysItExactlyOnce(String kind) throws Exception {
        Merchant merchant = merchant("Race in-flight " + kind);
        UUID paid = capture(merchant, 50_000, T0.plusSeconds(10));
        payoutService.createPayouts(T0.minusSeconds(3600));
        Instant cutoff = T0.plusSeconds(100);
        Instant dated = T0.plusSeconds(50);
        UUID racingPayment = kind.equals("PAYMENT_REFUND") ? paid : null;

        int[] activityPid = new int[1];
        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        Future<UUID> activity = pool.submit(() -> tx.execute(status -> {
            UUID source;
            if (racingPayment == null) {
                source = captureUndated(merchant, 7_000);
            } else {
                source = refundService.createRefund(merchant.getId(), racingPayment, "ref-race-" + UUID.randomUUID(),
                        CreateRefundRequest.builder().amountCents(4_000L).reason("Race").build()).getId();
            }
            paymentRepository.flush();
            jdbc.update("UPDATE journals SET posted_at = ? WHERE source_type = ? AND source_id = ?",
                    java.sql.Timestamp.from(dated), kind, source.toString());
            activityPid[0] = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            written.countDown();
            try {
                assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
            return source;
        }));
        assertThat(written.await(15, TimeUnit.SECONDS)).isTrue();

        Future<CreateOutcome> run = pool.submit(() -> payoutService.createForMerchant(merchant.getId(), cutoff));
        boolean blocked = waitUntilDoneOrBlocked(run, activityPid[0]);
        release.countDown();
        UUID source = activity.get(15, TimeUnit.SECONDS);
        CreateOutcome first = run.get(15, TimeUnit.SECONDS);
        UUID racingJournal = journalOf(kind, source);

        // Hibernate's PostgreSQL dialect emits FOR NO KEY UPDATE for PESSIMISTIC_WRITE, which does not conflict with
        // the key-share lock an in-flight ledger insert holds: the payout never waits for captures or refunds.
        assertThat(blocked).as("payout waited for an in-flight %s", kind).isFalse();
        assertThat(first.result()).isEqualTo(CreateResult.CREATED);
        assertThat(itemJournals(first.payoutId())).as("uncommitted row is invisible to this cycle").doesNotContain(racingJournal);

        CreateOutcome next = payoutService.createForMerchant(merchant.getId(), T0.plusSeconds(200));
        if (kind.equals("PAYMENT_CAPTURE")) {
            assertThat(next.result()).isEqualTo(CreateResult.CREATED);
            assertThat(itemJournals(next.payoutId())).containsExactly(racingJournal);
        } else {
            // A lone refund nets negative: it stays unpaid and carries forward, still never lost.
            assertThat(next.result()).isEqualTo(CreateResult.CARRIED_FORWARD);
            assertThat(next.amountCents()).isEqualTo(-refundNet(4_000));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payout_items WHERE journal_id = ?", Long.class, racingJournal))
                .isLessThanOrEqualTo(1);
        assertInvariants();
    }

    /** True when the payout run is blocked by the in-flight activity's connection, false when it finished first. */
    private boolean waitUntilDoneOrBlocked(Future<?> run, int activityPid) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (run.isDone()) {
                return false;
            }
            if (blockedBy(activityPid) > 0) {
                return true;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        throw new AssertionError("Payout neither finished nor blocked");
    }
}
