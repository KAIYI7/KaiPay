package com.lky.kaipay.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.AbstractPostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

/** The races of the design. A held lock or uncommitted row stays until every competitor waits behind it, so they overlap. */
class InvitationConcurrencyIntegrationTest extends AbstractPostgresIntegrationTest {
    private static final String PASSWORD = "chosen-by-the-person-1";

    @Autowired private TestRestTemplate http;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper mapper;

    private ExecutorService pool;
    private SecurityHttpFixtures.Account admin;
    private HttpHeaders adminHeaders;

    @BeforeEach void start() {
        pool = Executors.newFixedThreadPool(2);
        admin = security().provision("ADMIN", true);
        adminHeaders = security().login(admin).headers();
    }

    @AfterEach void stop() throws InterruptedException {
        pool.shutdownNow();
        // Blocked JDBC calls ignore interrupts: let competitors finish before their rows are deleted.
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }

    @Test void theSameCodeTwiceAtOnceCreatesOneAccount() throws Exception {
        String code = invite("twice.at.once", adminHeaders);
        var first = anonymous();
        var second = anonymous();
        var calls = behind(lockInvitation("twice.at.once"), 2, true,
                () -> accept(first, "twice.at.once", code), () -> accept(second, "twice.at.once", code));

        assertThat(statuses(calls)).containsExactlyInAnyOrder(204, 422);
        assertThat(count("demo_users WHERE username = 'twice.at.once'")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM merchant_user_invitations", String.class)).isEqualTo("ACCEPTED");
    }

    @Test void acceptingAndCancellingAtOnceHaveOneWinner() throws Exception {
        String code = invite("accept.or.cancel", adminHeaders);
        UUID id = jdbc.queryForObject("SELECT id FROM merchant_user_invitations", UUID.class);
        var browser = anonymous();
        var calls = behind(lockInvitation("accept.or.cancel"), 2, true, () -> accept(browser, "accept.or.cancel", code),
                () -> http.exchange(InvitationIntegrationTest.ADMIN + "/" + id + "/cancel", HttpMethod.POST,
                        new HttpEntity<>(adminHeaders), String.class));

        var outcome = statuses(calls);
        String status = jdbc.queryForObject("SELECT status FROM merchant_user_invitations", String.class);
        if (outcome.equals(List.of(204, 409))) {
            assertThat(status).isEqualTo("ACCEPTED");
            assertThat(count("demo_users WHERE username = 'accept.or.cancel'")).isEqualTo(1);
        } else {
            assertThat(outcome).isEqualTo(List.of(422, 200));
            assertThat(status).isEqualTo("CANCELLED");
            assertThat(count("demo_users WHERE username = 'accept.or.cancel'")).isZero();
        }
    }

    @Test void theOperatorCommandTakingTheNameFirstLeavesTheInvitationOpen() throws Exception {
        String code = invite("operator.race", adminHeaders);
        var browser = anonymous();
        var calls = behind("INSERT INTO demo_users (id, username, password_hash, role) VALUES ('" + UUID.randomUUID()
                + "', 'operator.race', 'synthetic-hash-fixture', 'MERCHANT')", 1, true, () -> accept(browser, "operator.race", code));

        assertThat(statuses(calls)).containsExactly(409);
        assertThat(count("demo_users WHERE username = 'operator.race'")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT password_hash FROM demo_users WHERE username = 'operator.race'", String.class))
                .isEqualTo("synthetic-hash-fixture");
        assertThat(jdbc.queryForObject("SELECT status FROM merchant_user_invitations", String.class)).isEqualTo("OPEN");
    }

    @Test void twoAdministratorsInvitingTheSameNameGiveOneInvitation() throws Exception {
        var otherAdmin = security().login(security().provision("ADMIN", true)).headers();
        // Both wait behind an uncommitted open invitation that is then rolled back, so they meet at the unique index.
        var calls = behind("INSERT INTO merchant_user_invitations (id, username, code_hash, status, invited_by, created_at, expires_at) "
                        + "VALUES ('" + UUID.randomUUID() + "', 'same.name', decode(repeat('ab', 32), 'hex'), 'OPEN', '" + admin.id()
                        + "', now(), now() + interval '1 hour')", 2, false,
                () -> post(Map.of("username", "same.name"), adminHeaders), () -> post(Map.of("username", "same.name"), otherAdmin));

        assertThat(statuses(calls)).containsExactlyInAnyOrder(201, 409);
        assertThat(count("merchant_user_invitations WHERE username = 'same.name'")).isEqualTo(1);
    }

    @Test void anInviteWaitingForAnAcceptanceOfTheSameNameIsRolledBack() throws Exception {
        invite("both.race", adminHeaders);
        UUID invitation = jdbc.queryForObject("SELECT id FROM merchant_user_invitations", UUID.class);
        UUID user = UUID.randomUUID();
        // The holder does what an acceptance does, and has not committed yet.
        var calls = behind("INSERT INTO demo_users (id, username, password_hash, role) VALUES ('" + user
                        + "', 'both.race', 'synthetic-hash-fixture', 'MERCHANT'); UPDATE merchant_user_invitations SET status = 'ACCEPTED', "
                        + "user_id = '" + user + "', closed_at = statement_timestamp() WHERE id = '" + invitation + "'", 1, true,
                () -> post(Map.of("username", "both.race"), adminHeaders));

        var refused = calls.get(0).get();
        assertThat(refused.getStatusCode().value()).as(refused.getBody()).isEqualTo(409);
        assertThat(mapper.readTree(refused.getBody()).path("message").asText()).isEqualTo("An account named both.race already exists");
        assertThat(count("merchant_user_invitations WHERE username = 'both.race' AND status = 'OPEN'")).isZero();
        assertThat(count("merchant_user_invitations")).isEqualTo(1);
    }

    /** Runs the holder's statements, starts the calls, waits until the expected number is blocked, then lets go. */
    @SafeVarargs
    private <T> List<Future<T>> behind(String holderSql, int waiters, boolean commit, Callable<T>... competitors) throws Exception {
        try (Connection holder = connection()) {
            holder.setAutoCommit(false);
            try (var statement = holder.createStatement()) {
                statement.execute(holderSql);
                List<Future<T>> calls = java.util.Arrays.stream(competitors).map(pool::submit).toList();
                awaitWaiters(waiters, backendPid(holder), calls);
                if (commit) holder.commit();
                else holder.rollback();
                for (Future<T> call : calls) call.get(30, TimeUnit.SECONDS);
                return calls;
            }
        }
    }

    private <T> void awaitWaiters(int expected, int holderPid, List<Future<T>> competitors) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            // Waiters queue behind each other, so count indirect waiters too.
            long waiting = jdbc.queryForObject("WITH RECURSIVE waiting(pid) AS ("
                    + " SELECT a.pid FROM pg_stat_activity a WHERE ? = ANY (pg_blocking_pids(a.pid))"
                    + " UNION SELECT a.pid FROM pg_stat_activity a JOIN waiting w ON w.pid = ANY (pg_blocking_pids(a.pid))"
                    + ") SELECT count(*) FROM waiting", Long.class, holderPid);
            if (waiting >= expected) return;
            for (Future<T> competitor : competitors) {
                if (competitor.isDone()) {
                    throw new AssertionError("A competitor finished without waiting: " + outcome(competitor));
                }
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        throw new AssertionError("The competitors never waited on the holder");
    }

    private static String outcome(Future<?> competitor) {
        try {
            return String.valueOf(competitor.get());
        } catch (Exception failure) {
            return failure.toString();
        }
    }

    private static String lockInvitation(String username) {
        return "SELECT id FROM merchant_user_invitations WHERE username = '" + username + "' FOR UPDATE";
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

    private String invite(String username, HttpHeaders headers) throws Exception {
        var created = post(Map.of("username", username), headers);
        assertThat(created.getStatusCode().value()).as(created.getBody()).isEqualTo(201);
        return mapper.readTree(created.getBody()).path("data").path("setupCode").asText();
    }

    private ResponseEntity<String> post(Object body, HttpHeaders headers) {
        HttpHeaders json = new HttpHeaders();
        json.putAll(headers);
        json.setContentType(MediaType.APPLICATION_JSON);
        return http.exchange(InvitationIntegrationTest.ADMIN, HttpMethod.POST, new HttpEntity<>(body, json), String.class);
    }

    private ResponseEntity<String> accept(SecurityHttpFixtures.Browser browser, String username, String code) {
        HttpHeaders headers = browser.headers();
        headers.set(HttpHeaders.CONTENT_TYPE, InvitationIntegrationTest.FORM);
        return http.exchange(InvitationIntegrationTest.ACCEPT, HttpMethod.POST, new HttpEntity<>(
                InvitationIntegrationTest.form("username", username, "code", code, "password", PASSWORD), headers), String.class);
    }

    private SecurityHttpFixtures.Browser anonymous() {
        var browser = new SecurityHttpFixtures.Browser();
        security().refresh(browser);
        return browser;
    }

    private static List<Integer> statuses(List<Future<ResponseEntity<String>>> calls) throws Exception {
        var statuses = new java.util.ArrayList<Integer>();
        for (var call : calls) statuses.add(call.get().getStatusCode().value());
        return statuses;
    }

    private long count(String fromWhere) {
        return jdbc.queryForObject("SELECT count(*) FROM " + fromWhere, Long.class);
    }
}
