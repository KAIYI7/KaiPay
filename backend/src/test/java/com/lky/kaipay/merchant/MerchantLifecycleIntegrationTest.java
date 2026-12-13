package com.lky.kaipay.merchant;

import com.lky.kaipay.AbstractPostgresIntegrationTest;
import com.lky.kaipay.merchant.domain.MerchantStatus;
import com.lky.kaipay.merchant.repository.MerchantRepository;
import com.lky.kaipay.merchant.service.MerchantLifecycleService;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.Attribution;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.ChangeResult;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.MerchantRef;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.StatusChange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static com.lky.kaipay.merchant.domain.MerchantStatus.ACTIVE;
import static com.lky.kaipay.merchant.domain.MerchantStatus.INACTIVE;
import static com.lky.kaipay.merchant.domain.MerchantStatus.SUSPENDED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Creation, status changes, their history and their races, against PostgreSQL. */
class MerchantLifecycleIntegrationTest extends AbstractPostgresIntegrationTest {

    private static final String PREFIX = "Lifecycle test ";
    private static final Attribution BY = new Attribution("operator_fixture", "TEST");

    @Autowired private MerchantLifecycleService lifecycle;
    @Autowired private MerchantRepository merchantRepository;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;

    private ExecutorService pool;

    @BeforeEach
    void startPool() {
        pool = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void cleanup() throws InterruptedException {
        pool.shutdownNow();
        // Blocked JDBC calls ignore interrupts: let competitors finish before their rows are deleted.
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        String mine = "(SELECT id FROM merchants WHERE name LIKE '" + PREFIX + "%')";
        jdbc.update("DELETE FROM merchant_status_events WHERE merchant_id IN " + mine);
        jdbc.update("DELETE FROM customers WHERE merchant_id IN " + mine);
        jdbc.update("DELETE FROM merchants WHERE name LIKE '" + PREFIX + "%'");
    }

    private UUID merchantIn(MerchantStatus status) {
        UUID id = lifecycle.create(PREFIX + UUID.randomUUID(), BY).merchantId();
        if (status != ACTIVE) {
            assertThat(lifecycle.changeStatus(id, ACTIVE, status, BY).result()).isEqualTo(ChangeResult.CHANGED);
        }
        return id;
    }

    private String status(UUID merchant) {
        return jdbc.queryForObject("SELECT status FROM merchants WHERE id = ?", String.class, merchant);
    }

    /** Oldest first, as "from>to actor reason". */
    private List<String> history(UUID merchant) {
        return jdbc.query("SELECT * FROM merchant_status_events WHERE merchant_id = ? ORDER BY id",
                (row, index) -> row.getString("from_status") + ">" + row.getString("to_status") + " "
                        + row.getString("actor") + " " + row.getString("reason_code"), merchant);
    }

    private long count(String table, UUID merchant) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE merchant_id = ?", Long.class, merchant);
    }

    @Test
    void createWritesAnActiveMerchantItsCustomerAndItsFirstEvent() {
        String name = PREFIX + "Kedai Kopi";
        MerchantRef created = lifecycle.create("  " + name + " ", new Attribution("setup-1", "DEMO_SETUP"));

        var merchant = merchantRepository.findById(created.merchantId()).orElseThrow();
        assertThat(merchant.getName()).isEqualTo(name);
        assertThat(merchant.getStatus()).isEqualTo(ACTIVE);
        assertThat(merchant.getApiKeyHash()).isNull();
        assertThat(merchant.getWebhookUrl()).isNull();
        assertThat(jdbc.queryForMap("SELECT merchant_id, email FROM customers WHERE id = ?", created.customerId()))
                .containsEntry("merchant_id", created.merchantId()).containsEntry("email", "demo-customer@example.invalid");
        assertThat(history(created.merchantId())).containsExactly("null>ACTIVE setup-1 DEMO_SETUP");
        assertThat(count("accounts", created.merchantId())).as("accounts stay lazy").isZero();
        assertThat(count("demo_merchant_memberships", created.merchantId())).isZero();

        // Two merchants may share a name, a null legacy hash and the default customer's address.
        MerchantRef second = lifecycle.create(name, BY);
        assertThat(lifecycle.findByName(name.toUpperCase())).containsExactly(created, second);
    }

    @Test
    void createJoinsTheCallersTransaction() {
        MerchantRef[] created = new MerchantRef[1];
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            created[0] = lifecycle.create(PREFIX + "rolled back", BY);
            assertThat(status(created[0].merchantId())).isEqualTo("ACTIVE");
            throw new IllegalStateException("caller failed later");
        })).hasMessage("caller failed later");
        assertThat(merchantRepository.findById(created[0].merchantId())).isEmpty();
        assertThat(count("customers", created[0].merchantId())).isZero();
        assertThat(history(created[0].merchantId())).isEmpty();
    }

    @Test
    void aFailedEventRollsTheWholeCommandBack() {
        UUID merchant = merchantIn(ACTIVE);
        Attribution rejected = new Attribution("operator_fixture", "REJECT_ME");
        long customers = jdbc.queryForObject("SELECT count(*) FROM customers", Long.class);
        jdbc.execute("ALTER TABLE merchant_status_events ADD CONSTRAINT ck_test_reject CHECK (reason_code <> 'REJECT_ME') NOT VALID");
        try {
            assertThatThrownBy(() -> lifecycle.changeStatus(merchant, ACTIVE, SUSPENDED, rejected))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> lifecycle.create(PREFIX + "never created", rejected))
                    .isInstanceOf(DataIntegrityViolationException.class);
        } finally {
            jdbc.execute("ALTER TABLE merchant_status_events DROP CONSTRAINT ck_test_reject");
        }
        assertThat(status(merchant)).isEqualTo("ACTIVE");
        assertThat(history(merchant)).hasSize(1);
        assertThat(lifecycle.findByName(PREFIX + "never created")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM customers", Long.class)).isEqualTo(customers);
    }

    @ParameterizedTest
    @CsvSource({"ACTIVE,SUSPENDED", "ACTIVE,INACTIVE", "SUSPENDED,ACTIVE", "SUSPENDED,INACTIVE", "INACTIVE,ACTIVE"})
    void everyAllowedChangeUpdatesTheMerchantAndAddsOneEvent(MerchantStatus from, MerchantStatus to) {
        UUID merchant = merchantIn(from);
        List<String> before = history(merchant);
        var updatedAt = jdbc.queryForObject("SELECT updated_at FROM merchants WHERE id = ?", OffsetDateTime.class, merchant);

        assertThat(lifecycle.changeStatus(merchant, from, to, new Attribution("second-operator", "RISK_REVIEW")))
                .isEqualTo(new StatusChange(ChangeResult.CHANGED, to));

        assertThat(status(merchant)).isEqualTo(to.name());
        assertThat(history(merchant)).hasSize(before.size() + 1).startsWith(before.toArray(String[]::new))
                .endsWith(from + ">" + to + " second-operator RISK_REVIEW");
        assertThat(jdbc.queryForObject("SELECT updated_at FROM merchants WHERE id = ?", OffsetDateTime.class, merchant)).isAfter(updatedAt);
    }

    @ParameterizedTest
    @CsvSource({"ACTIVE,ACTIVE", "SUSPENDED,SUSPENDED", "INACTIVE,INACTIVE", "INACTIVE,SUSPENDED"})
    void aChangeThatIsNotATransitionIsRejected(MerchantStatus from, MerchantStatus to) {
        UUID merchant = merchantIn(from);
        List<String> before = history(merchant);
        assertThatThrownBy(() -> lifecycle.changeStatus(merchant, from, to, BY)).isInstanceOf(IllegalArgumentException.class);
        assertThat(status(merchant)).isEqualTo(from.name());
        assertThat(history(merchant)).isEqualTo(before);
        // The database holds the same map.
        assertThatThrownBy(() -> jdbc.update("INSERT INTO merchant_status_events (merchant_id, from_status, to_status, actor, reason_code) "
                + "VALUES (?, ?, ?, 'x', 'X')", merchant, from.name(), to.name())).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void aWrongExpectedStatusOrAnUnknownMerchantChangesNothing() {
        UUID merchant = merchantIn(INACTIVE);
        List<String> before = history(merchant);
        // An operator lifting a suspension must not reopen a merchant that someone closed in the meantime.
        assertThat(lifecycle.changeStatus(merchant, SUSPENDED, ACTIVE, BY)).isEqualTo(new StatusChange(ChangeResult.STATUS_MISMATCH, INACTIVE));
        assertThat(lifecycle.changeStatus(UUID.randomUUID(), ACTIVE, SUSPENDED, BY)).isEqualTo(new StatusChange(ChangeResult.NOT_FOUND, null));
        assertThat(status(merchant)).isEqualTo("INACTIVE");
        assertThat(history(merchant)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "Tab\tinside", "Null\0inside"})
    void anUnusableNameIsRejected(String name) {
        assertThatThrownBy(() -> lifecycle.create(name, BY)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void namesUpTo100CharactersFit() {
        String longest = PREFIX + "n".repeat(100 - PREFIX.length());
        assertThat(lifecycle.create(longest, BY).status()).isEqualTo(ACTIVE);
        assertThatThrownBy(() -> lifecycle.create(longest + "n", BY)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> lifecycle.create(null, BY)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @CsvSource(value = {"'',TEST", "two words,TEST", "name@example.test,TEST", "NULL,TEST", "ok,''", "ok,lower_case", "ok,WITH SPACE", "ok,NULL"}, nullValues = "NULL")
    void attributionIsRequiredAndBounded(String actor, String reason) {
        assertThatThrownBy(() -> new Attribution(actor, reason)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Attribution("a".repeat(101), "TEST")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Attribution("ok", "R".repeat(41))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void historyCannotBeEditedAndItsMerchantCannotBeDeleted() {
        UUID merchant = merchantIn(SUSPENDED);
        jdbc.update("DELETE FROM customers WHERE merchant_id = ?", merchant);
        assertThatThrownBy(() -> jdbc.update("UPDATE merchant_status_events SET actor = 'someone_else' WHERE merchant_id = ?", merchant))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("immutable");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM merchants WHERE id = ?", merchant)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE merchants SET status = 'TERMINATED' WHERE id = ?", merchant)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(history(merchant)).containsExactly("null>ACTIVE operator_fixture TEST", "ACTIVE>SUSPENDED operator_fixture TEST");
    }

    @Test
    void aDirectSqlChangeIsNotDetectedButTheNextEventShowsTheRealStart() {
        UUID merchant = merchantIn(ACTIVE);
        jdbc.update("UPDATE merchants SET status = 'SUSPENDED' WHERE id = ?", merchant);
        assertThat(lifecycle.changeStatus(merchant, SUSPENDED, ACTIVE, BY).result()).isEqualTo(ChangeResult.CHANGED);
        assertThat(history(merchant)).containsExactly("null>ACTIVE operator_fixture TEST", "SUSPENDED>ACTIVE operator_fixture TEST");
    }

    /** Both changes wait on the same held row lock, so they really overlap. */
    @ParameterizedTest
    @CsvSource({"ACTIVE,SUSPENDED,SUSPENDED", "ACTIVE,SUSPENDED,INACTIVE", "SUSPENDED,ACTIVE,INACTIVE"})
    void ofTwoConcurrentChangesFromOneStatusExactlyOneApplies(MerchantStatus from, MerchantStatus first, MerchantStatus second) throws Exception {
        UUID merchant = merchantIn(from);
        int before = history(merchant).size();
        List<Future<StatusChange>> changes;
        try (Connection holder = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            holder.setAutoCommit(false);
            try (var statement = holder.prepareStatement("SELECT pg_backend_pid() FROM merchants WHERE id = ? FOR UPDATE")) {
                statement.setObject(1, merchant);
                var locked = statement.executeQuery();
                assertThat(locked.next()).isTrue();
                changes = List.of(pool.submit(() -> lifecycle.changeStatus(merchant, from, first, new Attribution("first", "RACE"))),
                        pool.submit(() -> lifecycle.changeStatus(merchant, from, second, new Attribution("second", "RACE"))));
                awaitWaiters(2, locked.getInt(1), changes);
            }
            holder.commit();
        }
        StatusChange a = changes.get(0).get(15, TimeUnit.SECONDS);
        StatusChange b = changes.get(1).get(15, TimeUnit.SECONDS);
        assertThat(List.of(a.result(), b.result())).containsExactlyInAnyOrder(ChangeResult.CHANGED, ChangeResult.STATUS_MISMATCH);
        boolean firstWon = a.result() == ChangeResult.CHANGED;
        MerchantStatus won = firstWon ? first : second;
        assertThat(firstWon ? b.status() : a.status()).as("the loser is told the new status").isEqualTo(won);
        assertThat(status(merchant)).isEqualTo(won.name());
        assertThat(history(merchant)).hasSize(before + 1).endsWith(from + ">" + won + " " + (firstWon ? "first" : "second") + " RACE");
    }

    private void awaitWaiters(int expected, int holderPid, List<? extends Future<?>> competitors) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            // Row-lock waiters queue behind each other, so count indirect waiters too.
            long waiting = jdbc.queryForObject("WITH RECURSIVE waiting(pid) AS ("
                    + " SELECT a.pid FROM pg_stat_activity a WHERE ? = ANY (pg_blocking_pids(a.pid))"
                    + " UNION SELECT a.pid FROM pg_stat_activity a JOIN waiting w ON w.pid = ANY (pg_blocking_pids(a.pid))"
                    + ") SELECT count(*) FROM waiting", Long.class, holderPid);
            if (waiting >= expected) {
                return;
            }
            for (Future<?> competitor : competitors) {
                assertThat(competitor.isDone()).as("a change finished without waiting for the row lock").isFalse();
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        throw new AssertionError("The changes never waited on the held row lock");
    }

    @Test
    void eventOrderFollowsCommitsEvenWhenTheLaterChangeStartedItsTransactionFirst() throws Exception {
        UUID merchant = merchantIn(ACTIVE);
        new TransactionTemplate(transactionManager).executeWithoutResult(early -> {
            OffsetDateTime earlyStart = jdbc.queryForObject("SELECT now()", OffsetDateTime.class);
            try {
                assertThat(pool.submit(() -> lifecycle.changeStatus(merchant, ACTIVE, SUSPENDED, new Attribution("inner", "ORDER")))
                        .get(15, TimeUnit.SECONDS).result()).isEqualTo(ChangeResult.CHANGED);
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
            assertThat(lifecycle.changeStatus(merchant, SUSPENDED, INACTIVE, new Attribution("outer", "ORDER")).result()).isEqualTo(ChangeResult.CHANGED);
            assertThat(jdbc.queryForList("SELECT created_at FROM merchant_status_events WHERE merchant_id = ? ORDER BY id", OffsetDateTime.class, merchant))
                    .isSorted().last().satisfies(last -> assertThat(last).isAfter(earlyStart));
        });
        assertThat(history(merchant)).endsWith("ACTIVE>SUSPENDED inner ORDER", "SUSPENDED>INACTIVE outer ORDER");
    }
}
