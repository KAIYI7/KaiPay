package com.lky.kaipay.onboarding;

import com.lky.kaipay.common.exception.ConflictException;
import com.lky.kaipay.merchant.service.MerchantLifecycleService;
import com.lky.kaipay.onboarding.service.OnboardingReviewService;
import com.lky.kaipay.security.DemoIdentityStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Races. Each one holds a lock until both competitors wait behind it, so they really overlap. */
class OnboardingConcurrencyIntegrationTest extends AbstractOnboardingIntegrationTest {

    @Autowired private OnboardingReviewService reviews;
    @Autowired private DemoIdentityStore identities;
    @Autowired private MerchantLifecycleService merchants;

    private ExecutorService pool;

    @BeforeEach
    void startPool() {
        pool = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void stopPool() throws InterruptedException {
        pool.shutdownNow();
        // Blocked JDBC calls ignore interrupts: let competitors finish before their rows are deleted.
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }

    /** Runs the holder's statement, starts both calls, waits until both are blocked, then lets go. */
    private <T> List<Future<T>> behind(String holderSql, boolean commit, Callable<T> first, Callable<T> second) throws Exception {
        try (Connection holder = connection()) {
            holder.setAutoCommit(false);
            try (var statement = holder.createStatement()) {
                statement.execute(holderSql);
                List<Future<T>> calls = List.of(pool.submit(first), pool.submit(second));
                awaitWaiters(2, backendPid(holder), calls);
                if (commit) {
                    holder.commit();
                } else {
                    holder.rollback();
                }
                for (Future<T> call : calls) {
                    call.get(15, TimeUnit.SECONDS);
                }
                return calls;
            }
        }
    }

    private static Connection connection() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    private static int backendPid(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var row = statement.executeQuery("SELECT pg_backend_pid()")) {
            row.next();
            return row.getInt(1);
        }
    }

    private <T> void awaitWaiters(int expected, int holderPid, List<Future<T>> competitors) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            // Waiters queue behind each other, so count indirect waiters too.
            long waiting = jdbc.queryForObject("WITH RECURSIVE waiting(pid) AS ("
                    + " SELECT a.pid FROM pg_stat_activity a WHERE ? = ANY (pg_blocking_pids(a.pid))"
                    + " UNION SELECT a.pid FROM pg_stat_activity a JOIN waiting w ON w.pid = ANY (pg_blocking_pids(a.pid))"
                    + ") SELECT count(*) FROM waiting", Long.class, holderPid);
            if (waiting >= expected) {
                return;
            }
            for (Future<T> competitor : competitors) {
                assertThat(competitor.isDone()).as("a competitor finished without waiting").isFalse();
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        throw new AssertionError("The competitors never waited on the held lock");
    }

    private static String lockRow(Seen application) {
        return "SELECT id FROM merchant_applications WHERE id = '" + application.id() + "' FOR UPDATE";
    }

    /** One call succeeded and the other was told that the application had changed. Returns the successful one. */
    private String winner(List<Future<ResponseEntity<String>>> calls) throws Exception {
        var first = calls.get(0).get();
        var second = calls.get(1).get();
        assertThat(List.of(first.getStatusCode().value(), second.getStatusCode().value())).containsExactlyInAnyOrder(200, 409);
        ResponseEntity<String> won = first.getStatusCode().value() == 200 ? first : second;
        ResponseEntity<String> lost = won == first ? second : first;
        String status = data(won).path("status").asText();
        assertThat(refusal(lost, 409)).contains("It is now " + status);
        return status;
    }

    @Test
    void twoConcurrentApprovalsCreateOneMerchant() throws Exception {
        Seen pending = recommended(applicant, MATCHING);
        User thirdAdmin = user("ADMIN");
        long merchantsBefore = count("merchants");
        long customersBefore = count("customers");
        long eventsBefore = count("merchant_status_events");

        var calls = behind(lockRow(pending), true, () -> decide("approve", pending, null, secondAdmin),
                () -> decide("approve", pending, null, thirdAdmin));

        assertThat(winner(calls)).isEqualTo("APPROVED");
        assertThat(count("merchants")).isEqualTo(merchantsBefore + 1);
        assertThat(count("customers")).isEqualTo(customersBefore + 1);
        assertThat(count("merchant_status_events")).isEqualTo(eventsBefore + 1);
        assertThat(count("demo_merchant_memberships")).isEqualTo(1);
        assertThat(history(pending.id())).hasSize(4);
    }

    @ParameterizedTest
    @ValueSource(strings = {"reject", "request-changes"})
    void anApprovalAndADifferentDecisionCannotBothApply(String other) throws Exception {
        Seen pending = recommended(applicant, MATCHING);
        long merchantsBefore = count("merchants");
        String reason = other.equals("reject") ? "BUSINESS_NOT_SUPPORTED" : "BUSINESS_DETAILS_UNCLEAR";

        String won = winner(behind(lockRow(pending), true, () -> decide("approve", pending, null, secondAdmin),
                () -> decide(other, pending, reason, firstAdmin)));

        assertThat(status(pending.id())).isEqualTo(won);
        assertThat(count("merchants")).isEqualTo(merchantsBefore + (won.equals("APPROVED") ? 1 : 0));
        assertThat(count("demo_merchant_memberships")).isEqualTo(won.equals("APPROVED") ? 1 : 0);
        assertThat(history(pending.id())).hasSize(4);
    }

    @Test
    void aWithdrawalAndTheStartOfAReviewCannotBothApply() throws Exception {
        Seen submitted = submit(applicant, MATCHING);
        String won = winner(behind(lockRow(submitted), true, () -> withdraw(submitted, applicant),
                () -> decide("start-review", submitted, null, firstAdmin)));
        assertThat(won).isIn("WITHDRAWN", "IN_REVIEW");
        assertThat(status(submitted.id())).isEqualTo(won);
        assertThat(history(submitted.id())).hasSize(2);
    }

    @Test
    void aDoubleSubmissionCreatesOneApplication() throws Exception {
        // An open application that is never committed makes both submissions wait on the unique index.
        String uncommitted = "INSERT INTO merchant_applications (id, applicant_user_id, status, version, legal_name, business_type,"
                + " registration_number, contact_email, description, registry_check) VALUES ('" + UUID.randomUUID() + "', '" + applicant.id()
                + "', 'SUBMITTED', 1, 'Never committed', 'OTHER', 'SIM-00000000', 'x@example.com', 'x', 'MATCH')";
        Callable<ResponseEntity<String>> submission = () -> post(OWN, submission(details(MATCHING)), applicant);

        var calls = behind(uncommitted, false, submission, submission);

        assertThat(calls).extracting(call -> call.get().getStatusCode().value()).containsExactlyInAnyOrder(201, 409);
        UUID created = jdbc.queryForObject("SELECT id FROM merchant_applications", UUID.class);
        for (var call : calls) {
            assertThat(call.get().getBody()).as("both answers name the one application").contains(created.toString());
        }
        assertThat(history(created)).hasSize(1);
    }

    /** Runs the real service with another limit, as the signed-in administrator, outside HTTP. */
    private Object approveAs(User admin, Seen application) {
        var principal = identities.findById(admin.id()).orElseThrow();
        SecurityContextHolder.setContext(new SecurityContextImpl(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities())));
        try {
            return reviews.approve(application.id(), application.version(), null).status().name();
        } catch (ConflictException refused) {
            return refused.getMessage();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void withLimit(int limit, Callable<?> test) throws Exception {
        Object target = AopTestUtils.getUltimateTargetObject(reviews);
        Object original = ReflectionTestUtils.getField(target, "maxActiveMerchants");
        ReflectionTestUtils.setField(target, "maxActiveMerchants", limit);
        try {
            test.call();
        } finally {
            ReflectionTestUtils.setField(target, "maxActiveMerchants", original);
        }
    }

    private int activeMerchants() {
        return jdbc.queryForObject("SELECT count(*) FROM merchants WHERE status = 'ACTIVE'", Integer.class);
    }

    @Test
    void theLastFreePlaceGoesToOneOfTwoConcurrentApprovals() throws Exception {
        Seen one = recommended(applicant, MATCHING);
        Seen two = recommended(user("MERCHANT"), MATCHING);
        int before = activeMerchants();
        withLimit(before + 1, () -> {
            // A merchant insert that is rolled back holds the table the way another writer would.
            var calls = behind("INSERT INTO merchants (id, name) VALUES ('" + UUID.randomUUID() + "', 'Never committed')", false,
                    () -> approveAs(secondAdmin, one), () -> approveAs(secondAdmin, two));
            assertThat(calls).extracting(call -> (String) call.get()).containsExactlyInAnyOrder("APPROVED",
                    "The limit of " + (before + 1) + " active merchants is reached. The application stays PENDING_APPROVAL");
            return null;
        });
        assertThat(activeMerchants()).isEqualTo(before + 1);
        assertThat(List.of(status(one.id()), status(two.id()))).containsExactlyInAnyOrder("APPROVED", "PENDING_APPROVAL");
    }

    @Test
    void onlyActiveMerchantsCountTowardsTheLimit() throws Exception {
        Seen pending = recommended(applicant, MATCHING);
        UUID other = merchants.create(NAME + " other", new MerchantLifecycleService.Attribution("operator_fixture", "TEST")).merchantId();
        try {
            withLimit(activeMerchants(), () -> {
                List<Object> before = stored(pending.id());
                assertThat((String) approveAs(secondAdmin, pending)).contains("The limit of");
                assertThat(stored(pending.id())).isEqualTo(before);
                jdbc.update("UPDATE merchants SET status = 'INACTIVE' WHERE id = ?", other);
                assertThat(approveAs(secondAdmin, pending)).isEqualTo("APPROVED");
                return null;
            });
        } finally {
            deleteMerchant(other);
        }
    }

    @Test
    void anApprovalGivesUpWhenAnotherMerchantChangeNeverEnds() throws Exception {
        Seen pending = recommended(applicant, MATCHING);
        List<Object> before = stored(pending.id());
        try (Connection holder = connection()) {
            holder.setAutoCommit(false);
            try (var statement = holder.createStatement()) {
                statement.execute("INSERT INTO merchants (id, name) VALUES ('" + UUID.randomUUID() + "', 'Never committed')");
                assertThat(refusal(decide("approve", pending, null, secondAdmin), 409)).contains("Nothing was approved; try again");
            }
            holder.rollback();
        }
        assertThat(stored(pending.id())).isEqualTo(before);
        assertThat(data(decide("approve", pending, null, secondAdmin)).path("status").asText()).isEqualTo("APPROVED");
    }

    @Test
    void anUnfinishedApprovalDoesNotStopPayments() throws Exception {
        var approved = data(decide("approve", recommended(applicant, MATCHING), null, secondAdmin));
        String customer = data(get(OWN + "/" + approved.path("applicationId").asText(), applicant)).path("customerId").asText();
        User nextApplicant = user("MERCHANT");
        Seen pending = recommended(nextApplicant, MATCHING);
        try (Connection holder = connection()) {
            holder.setAutoCommit(false);
            try (var statement = holder.createStatement()) {
                // The approval stops at the new membership, after it has locked the merchants table.
                statement.execute("SELECT id FROM demo_users WHERE id = '" + nextApplicant.id() + "' FOR UPDATE");
                var approval = pool.submit(() -> decide("approve", pending, null, secondAdmin));
                awaitWaiters(1, backendPid(holder), List.of(approval));
                assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE relation = 'merchants'::regclass AND granted"
                        + " AND mode = 'ShareRowExclusiveLock'", Long.class)).isEqualTo(1);

                assertThat(pay(applicant, approved.path("merchantId").asText(), customer).getStatusCode().value()).isEqualTo(201);

                assertThat(approval.isDone()).as("the approval still holds its lock").isFalse();
                holder.rollback();
                assertThat(data(approval.get(15, TimeUnit.SECONDS)).path("status").asText()).isEqualTo("APPROVED");
            }
        }
    }

    @Test
    void aLimitBelowOneIsRefusedAtStartup() {
        var constructor = OnboardingReviewService.class.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        assertThatThrownBy(() -> constructor.newInstance(null, null, null, null, null, 0))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }
}
