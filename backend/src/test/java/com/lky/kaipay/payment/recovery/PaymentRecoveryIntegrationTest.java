package com.lky.kaipay.payment.recovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.AbstractPostgresIntegrationTest;
import com.lky.kaipay.outbox.repository.PaymentEventOutboxRepository;
import com.lky.kaipay.outbox.service.OutboxEventPublisher;
import com.lky.kaipay.payment.consumer.PaymentProcessingConsumer;
import com.lky.kaipay.payment.domain.PaymentStatus;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.SchedulingAwareRunnable;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * Unfinished payments, written into the real database as a failure leaves them. Their events were never in this Kafka,
 * as if it had lost them. The outages themselves are in PaymentRecoveryOutageIntegrationTest.
 */
class PaymentRecoveryIntegrationTest extends AbstractPostgresIntegrationTest {
    private static final String TOPIC = "kaipay.payment.requests";
    private static final int MINUTE = 60, HOUR = 60 * MINUTE, DAY = 24 * HOUR;
    /** What recovery must never touch. The outbox and its own table are compared separately. */
    private static final List<String> UNTOUCHED = List.of("payments", "simulated_authorization_operations", "consumed_events",
            "dead_letter_events", "merchant_webhook_deliveries", "journals", "ledger_entries", "refunds");

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper mapper;
    @Autowired private OutboxEventPublisher publisher;
    @Autowired private PaymentEventOutboxRepository outbox;
    @Autowired private PaymentProcessingConsumer consumer;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private List<ScheduledTaskHolder> scheduled;
    @Autowired private TestRestTemplate http;

    private final UUID merchant = UUID.randomUUID();
    private final UUID customer = UUID.randomUUID();
    private PaymentRecovery recovery;

    private record Unfinished(UUID payment, UUID event, UUID outbox) {}

    @BeforeEach void prepare() {
        // Another suite's payment could have become old enough meanwhile.
        jdbc.update("DELETE FROM payment_events_outbox");
        jdbc.update("INSERT INTO merchants(id,name,api_key_hash,status) VALUES (?,'Payment recovery test',?,'ACTIVE')", merchant, merchant.toString());
        jdbc.update("INSERT INTO customers(id,merchant_id,email,full_name) VALUES (?,?,'recovery@example.test','Recovery')", customer, merchant);
        recovery = new PaymentRecovery(jdbc, 3);
    }

    @AfterEach void clean() {
        String mine = "(SELECT id FROM payments WHERE merchant_id = '" + merchant + "')";
        jdbc.update("DELETE FROM payment_event_resends");
        jdbc.update("DELETE FROM payment_events_outbox");
        jdbc.update("DELETE FROM ledger_entries WHERE journal_id IN (SELECT id FROM journals WHERE merchant_id = ?)", merchant);
        for (String table : List.of("merchant_webhook_deliveries", "consumed_events", "simulated_authorization_operations", "dead_letter_events", "refunds")) {
            jdbc.update("DELETE FROM " + table + " WHERE payment_id IN " + mine);
        }
        jdbc.update("DELETE FROM dead_letter_events WHERE payment_id IS NULL");
        for (String table : List.of("merchant_webhook_endpoints", "journals", "accounts", "payments", "customers", "demo_merchant_memberships")) {
            jdbc.update("DELETE FROM " + table + " WHERE merchant_id = ?", merchant);
        }
        jdbc.update("DELETE FROM merchants WHERE id = ?", merchant);
    }

    // --- which payments

    @ParameterizedTest
    @CsvSource({
            // state, answer, asked, currency, age in seconds, sent again before, last sent seconds ago
            "CREATED,NONE,0,MYR,86390,0,610",
            "PROCESSING,UNRESOLVED,0,MYR,86390,0,610",
            "PROCESSING,UNRESOLVED,2,MYR,86390,0,610",
            "PROCESSING,APPROVED,1,MYR,2592000,0,610",
            "PROCESSING,DECLINED,1,MYR,2592000,0,610",
            "PROCESSING,REJECTED_NO_ACCEPTANCE,1,MYR,2592000,0,610",
            "PROCESSING,APPROVED,1,USD,2592000,0,610",
            "CREATED,NONE,0,MYR,30000,1,3610",
            "CREATED,NONE,0,MYR,30000,2,21610",
    })
    void anUnfinishedPaymentIsSentAgain(String status, String answer, int asked, String currency, int age, int before, int sentAgo) {
        var payment = unfinished(status, answer, asked, 5000, currency, age, before, sentAgo);
        var untouched = rows(UNTOUCHED);
        var event = row(payment);

        assertThat(recovery.sendAgain()).isEqualTo(1);

        assertThat(resends(payment)).hasSize(before + 1).last().satisfies(note -> assertThat(note)
                .containsEntry("number", before + 1).containsEntry("payment_id", payment.payment())
                .containsEntry("payment_status", status).containsEntry("answer", answer)
                .containsEntry("previous_published_at", event.get("published_at")));
        var changed = row(payment);
        assertThat(changed).containsEntry("status", "PENDING").doesNotContainEntry("next_attempt_at", null);
        for (String column : List.of("status", "next_attempt_at")) { event.remove(column); changed.remove(column); }
        assertThat(changed).as("nothing else in the outbox row").isEqualTo(event);
        assertThat(rows(UNTOUCHED)).isEqualTo(untouched);
        assertThat(recovery.sendAgain()).as("it is on its way").isZero();
    }

    @ParameterizedTest
    @CsvSource({
            // The provider never answered (RM7,777.00)
            "PROCESSING,UNRESOLVED,3,MYR,3600,0,610",
            // Too old to ask
            "CREATED,NONE,0,MYR,86410,0,610",
            "PROCESSING,UNRESOLVED,0,MYR,86410,0,610",
            // Old records, and one that contradicts itself
            "PROCESSING,NONE,0,MYR,3600,0,610",
            "CREATED,UNRESOLVED,0,MYR,3600,0,610",
            "CREATED,NONE,0,USD,3600,0,610",
            "PROCESSING,UNRESOLVED,0,USD,3600,0,610",
            "CREATED,APPROVED,1,MYR,3600,0,610",
            // The waiting time is not over
            "CREATED,NONE,0,MYR,30000,0,590",
            "CREATED,NONE,0,MYR,30000,1,3590",
            "CREATED,NONE,0,MYR,30000,2,21590",
            // Three times were the last
            "CREATED,NONE,0,MYR,86000,3,80000",
            "PROCESSING,APPROVED,1,MYR,2592000,3,2000000",
    })
    void anotherPaymentIsLeftAlone(String status, String answer, int asked, String currency, int age, int before, int sentAgo) {
        assertNothingHappens(recovery, unfinished(status, answer, asked, 5000, currency, age, before, sentAgo));
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, mode = EnumSource.Mode.EXCLUDE, names = {"CREATED", "PROCESSING"})
    void aFinishedPaymentIsLeftAlone(PaymentStatus status) {
        assertNothingHappens(recovery, unfinished(status.name(), "APPROVED", 1, 5000, "MYR", HOUR, 0, HOUR));
    }

    @ParameterizedTest
    @CsvSource({"status = 'PENDING'", "status = 'QUARANTINED'", "event_type = 'PaymentCapturedEvent'", "published_at = NULL"})
    void anEventThatIsNotAPublishedInitiationIsLeftAlone(String change) {
        var payment = unfinished("CREATED", "NONE", 0, 5000, "MYR", HOUR, 0, HOUR);
        jdbc.update("UPDATE payment_events_outbox SET " + change + " WHERE id = ?", payment.outbox());
        assertNothingHappens(recovery, payment);
    }

    @Test void theThirdTimeIsTheLastUnlessTheSettingIsRaised() {
        var payment = unfinished("PROCESSING", "APPROVED", 1, 5000, "MYR", 30 * DAY, 0, DAY);
        for (int time = 1; time <= 3; time++) {
            assertThat(recovery.sendAgain()).isEqualTo(1);
            assertThat(resends(payment)).hasSize(time);
            published(payment, DAY);
        }
        assertNothingHappens(recovery, payment);
        assertThat(new PaymentRecovery(jdbc, 4).sendAgain()).isEqualTo(1);
        assertThat(resends(payment)).extracting(note -> note.get("number")).containsExactly(1, 2, 3, 4);
    }

    /** Nothing in KaiPay deletes a note. If somebody does, a number that is used twice would stop every round. */
    @Test void aMissingNoteStopsNobody() {
        var payment = unfinished("CREATED", "NONE", 0, 5000, "MYR", 10 * HOUR, 2, 7 * HOUR);
        jdbc.update("DELETE FROM payment_event_resends WHERE number = 1");
        assertThat(recovery.sendAgain()).isEqualTo(1);
        assertThat(resends(payment)).extracting(note -> note.get("number")).containsExactly(2, 3);
    }

    @Test void zeroSwitchesItOffAndLessIsRefused() {
        assertNothingHappens(new PaymentRecovery(jdbc, 0), unfinished("CREATED", "NONE", 0, 5000, "MYR", HOUR, 0, HOUR));
        assertThatThrownBy(() -> new PaymentRecovery(jdbc, -1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void itRunsOnceAMinuteAndThreeTimesIsTheDefault() throws Exception {
        assertThat(scheduled.stream().flatMap(holder -> holder.getScheduledTasks().stream()).map(ScheduledTask::getTask)
                .filter(task -> task.toString().contains("PaymentRecovery.sendAgain"))).singleElement()
                .isInstanceOfSatisfying(FixedDelayTask.class, task -> {
                    assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofMinutes(1));
                    assertThat(task.getInitialDelayDuration()).isEqualTo(Duration.ofMinutes(1));
                    assertThat(((SchedulingAwareRunnable) task.getRunnable()).getQualifier()).as("not the publisher's thread").isEqualTo("recoveryScheduler");
                });
        assertThat(new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yaml")).getFirst()
                .getProperty("kaipay.recovery.max-resends")).isEqualTo(3);
    }

    @Test void aRoundTakesTwentyAndThoseNeverSentAgainComeFirst() {
        for (int i = 0; i < 3; i++) unfinished("CREATED", "NONE", 0, 5000, "MYR", 20 * HOUR, 1, 2 * HOUR);
        for (int i = 0; i < 20; i++) unfinished("CREATED", "NONE", 0, 5000, "MYR", HOUR, 0, HOUR);
        assertThat(recovery.sendAgain()).isEqualTo(20);
        assertThat(count("payment_event_resends WHERE number = 1 AND created_at > now() - interval '1 minute'")).isEqualTo(20);
        assertThat(count("payment_event_resends WHERE number = 2")).isZero();
        assertThat(recovery.sendAgain()).isEqualTo(3);
        assertThat(recovery.sendAgain()).isZero();
    }

    @Test void theNoteAndTheChangeOfTheOutboxAreSavedTogetherOrNotAtAll() {
        var payment = unfinished("CREATED", "NONE", 0, 5000, "MYR", HOUR, 0, HOUR);
        jdbc.execute("CREATE FUNCTION recovery_refusal() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'refused by the test'; END $$");
        jdbc.execute("CREATE TRIGGER recovery_refusal BEFORE UPDATE ON payment_events_outbox FOR EACH ROW EXECUTE FUNCTION recovery_refusal()");
        try {
            assertThatThrownBy(recovery::sendAgain).isInstanceOf(DataAccessException.class);
        } finally {
            jdbc.execute("DROP TRIGGER recovery_refusal ON payment_events_outbox");
            jdbc.execute("DROP FUNCTION recovery_refusal()");
        }
        assertThat(resends(payment)).isEmpty();
        assertThat(recovery.sendAgain()).isEqualTo(1);
    }

    @Test void whileKafkaIsAwayOneTimeIsUsedAndNotMore() {
        var payment = unfinished("CREATED", "NONE", 0, 5000, "MYR", HOUR, 0, HOUR);
        var factory = new DefaultKafkaProducerFactory<String, String>(Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "127.0.0.1:1",
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class, ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.MAX_BLOCK_MS_CONFIG, 200));
        try {
            var unreachable = new OutboxEventPublisher(outbox, new KafkaTemplate<>(factory));
            int rounds = 0;
            for (int i = 0; i < 3; i++) {
                rounds += recovery.sendAgain();
                jdbc.update("UPDATE payment_events_outbox SET next_attempt_at = now() - interval '1 minute' WHERE id = ?", payment.outbox());
                assertThat(new TransactionTemplate(transactions).<Integer>execute(tx -> unreachable.publishPendingEvents())).isZero();
            }
            assertThat(rounds).isEqualTo(1);
        } finally { factory.destroy(); }
        assertThat(row(payment)).containsEntry("status", "PENDING").containsEntry("retry_count", 3);
        assertThat(resends(payment)).hasSize(1);
        publishUntil(() -> "AUTHORIZED".equals(status(payment)));
    }

    // --- two at the same moment

    /** The other round has locked the row and is not finished. */
    @Test void aSecondRoundPassesByWhatIsLockedAndDoesNotWait() throws Exception {
        var locked = unfinished("CREATED", "NONE", 0, 5000, "MYR", 2 * HOUR, 0, HOUR);
        try (var threads = Executors.newSingleThreadExecutor()) {
            int second = new TransactionTemplate(transactions).execute(tx -> {
                assertThat(recovery.sendAgain()).isEqualTo(1);
                return soon(threads.submit(recovery::sendAgain));
            });
            assertThat(second).isZero();
        }
        assertThat(resends(locked)).hasSize(1);
    }

    enum Meanwhile {
        /** The usual case: it waits for the publisher. */
        STILL_IN_THE_OUTBOX(null),
        PUBLISHED_AGAIN("published_at = now()"),
        /** Only an application clock that is far behind can write this. The key of the notes has the last word then. */
        PUBLISHED_AGAIN_BY_A_WRONG_CLOCK("published_at = now() - interval '11 minutes'");
        private final String change;
        Meanwhile(String change) { this.change = change; }
    }

    /** The second round has read its rows before the first one commits, and locks them only afterwards. */
    @ParameterizedTest @EnumSource(Meanwhile.class)
    void aRoundThatReadTooEarlyChecksTheRowAgainBeforeItWrites(Meanwhile meanwhile) throws Exception {
        var payment = unfinished("CREATED", "NONE", 0, 5000, "MYR", HOUR, 0, HOUR);
        jdbc.execute("CREATE FUNCTION recovery_pause() RETURNS int LANGUAGE plpgsql VOLATILE AS $$ BEGIN "
                + "PERFORM pg_advisory_lock_shared(727401); PERFORM pg_advisory_unlock_shared(727401); RETURN 0; END $$");
        String paused = PaymentRecovery.SEND_AGAIN.replace("r.sent < ?", "r.sent + recovery_pause() < ?");
        assertThat(paused).isNotEqualTo(PaymentRecovery.SEND_AGAIN);
        try (var threads = Executors.newSingleThreadExecutor(); var gate = connect()) {
            gate.createStatement().execute("SELECT pg_advisory_lock(727401)");
            Future<Integer> late = threads.submit(() -> jdbc.queryForList(paused, 3).size());
            await().atMost(Duration.ofSeconds(10)).until(() -> count("pg_locks WHERE locktype = 'advisory' AND NOT granted") == 1);
            assertThat(recovery.sendAgain()).as("the faster round").isEqualTo(1);
            if (meanwhile.change != null) {
                jdbc.update("UPDATE payment_events_outbox SET status = 'PUBLISHED', next_attempt_at = NULL, " + meanwhile.change + " WHERE id = ?", payment.outbox());
            }
            var before = row(payment);
            gate.createStatement().execute("SELECT pg_advisory_unlock(727401)");
            if (meanwhile == Meanwhile.PUBLISHED_AGAIN_BY_A_WRONG_CLOCK) {
                assertThatThrownBy(() -> late.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(DuplicateKeyException.class);
            } else {
                assertThat(soon(late)).isZero();
            }
            assertThat(row(payment)).isEqualTo(before);
        } finally { jdbc.execute("DROP FUNCTION recovery_pause()"); }
        assertThat(resends(payment)).hasSize(1);
    }

    /** The consumer holds these locks while it works on a payment. */
    @Test void recoveryNeverWaitsForThePaymentAndThePaymentNeverWaitsForRecovery() throws Exception {
        var payment = unfinished("PROCESSING", "UNRESOLVED", 0, 5000, "MYR", HOUR, 0, HOUR);
        try (var threads = Executors.newSingleThreadExecutor(); var working = connect()) {
            working.setAutoCommit(false);
            working.createStatement().execute("SELECT 1 FROM payments WHERE id = '" + payment.payment() + "' FOR UPDATE");
            working.createStatement().execute("SELECT 1 FROM simulated_authorization_operations WHERE payment_id = '" + payment.payment() + "' FOR UPDATE");
            assertThat(soon(threads.submit(recovery::sendAgain))).isEqualTo(1);
            working.rollback();
        }
        published(payment, 2 * HOUR);
        try (var threads = Executors.newSingleThreadExecutor()) {
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                assertThat(recovery.sendAgain()).isEqualTo(1);
                soon(threads.submit(() -> { deliver(payment); return null; }));
                assertThat(threads.submit(() -> status(payment))).succeedsWithin(Duration.ofSeconds(5)).isEqualTo("AUTHORIZED");
            });
        }
        assertFinished(payment, "AUTHORIZED");
    }

    /** A late delivery and the event that was sent again: both ask the provider, then both finish, held until both are there. */
    @Test void twoDeliveriesAtTheSameMomentGiveOneAuthorization() throws Exception {
        endpoint();
        var payment = unfinished("PROCESSING", "UNRESOLVED", 0, 5000, "MYR", HOUR, 0, HOUR);
        assertThat(recovery.sendAgain()).isEqualTo(1);
        try (var threads = Executors.newFixedThreadPool(2); var asking = connect(); var finishing = connect()) {
            asking.setAutoCommit(false);
            finishing.setAutoCommit(false);
            asking.createStatement().execute("SELECT 1 FROM simulated_authorization_operations WHERE payment_id = '" + payment.payment() + "' FOR UPDATE");
            var acknowledged = new AtomicInteger();
            Callable<Void> delivery = () -> { consumer.processPaymentRequest(message(payment), acknowledged::incrementAndGet); return null; };
            var late = threads.submit(delivery);
            var again = threads.submit(delivery);
            blocked(2, "simulated_authorization_operations");
            finishing.createStatement().execute("SELECT 1 FROM payments WHERE id = '" + payment.payment() + "' FOR UPDATE");
            asking.rollback();
            blocked(2, "from payments");
            finishing.rollback();
            soon(late);
            soon(again);
            assertThat(acknowledged).hasValue(2);
        }
        assertFinished(payment, "AUTHORIZED");
        assertThat(jdbc.queryForObject("SELECT version FROM payments WHERE id = ?", Long.class, payment.payment())).as("changed once").isEqualTo(1);
        assertThat(count("merchant_webhook_deliveries WHERE payment_id = '" + payment.payment() + "'")).isEqualTo(1);
    }

    /** Four instances search and two publish, while the real consumer works on the same payments. */
    @Test void manyRoundsPublishersAndTheConsumerTogether() throws Exception {
        endpoint();
        var payments = new ArrayList<Unfinished>();
        for (int i = 0; i < 60; i++) {
            payments.add(i % 3 == 0 ? unfinished("CREATED", "NONE", 0, 5000, "MYR", HOUR, 0, HOUR)
                    : i % 3 == 1 ? unfinished("PROCESSING", "UNRESOLVED", 0, 5000, "MYR", HOUR, 0, HOUR)
                    : unfinished("PROCESSING", "APPROVED", 1, 5000, "MYR", HOUR, 0, HOUR));
        }
        long deadlocks = deadlocks();
        try (var topic = topic(); var threads = Executors.newFixedThreadPool(6)) {
            var stop = new AtomicBoolean();
            var sent = new AtomicInteger();
            var loops = new ArrayList<Future<?>>();
            for (int i = 0; i < 6; i++) {
                Runnable step = i < 4 ? () -> sent.addAndGet(recovery.sendAgain()) : publisher::publishPendingEvents;
                loops.add(threads.submit(() -> { while (!stop.get()) step.run(); }));
            }
            try {
                await().atMost(Duration.ofSeconds(60)).until(() -> count("payments WHERE merchant_id = '" + merchant + "' AND status = 'AUTHORIZED'") == 60);
            } finally { stop.set(true); }
            for (var loop : loops) soon(loop);
            assertThat(sent).as("each payment once, although four searched").hasValue(60);
            assertThat(keys(topic)).isEqualTo(payments.stream().collect(Collectors.toMap(p -> p.payment().toString(), p -> 1L)));
        }
        for (var payment : payments) {
            assertThat(resends(payment)).hasSize(1);
            assertFinished(payment, "AUTHORIZED");
        }
        assertThat(count("merchant_webhook_deliveries WHERE merchant_id = '" + merchant + "'")).isEqualTo(60);
        assertThat(deadlocks()).isEqualTo(deadlocks);
    }

    // --- what becomes of them

    @ParameterizedTest
    @CsvSource({"5000,0,AUTHORIZED", "888800,2,AUTHORIZED", "888800,0,AUTHORIZED", "666600,0,FAILED", "999900,0,DECLINED"})
    void theProviderIsAskedAndThePaymentGetsItsRightFinalState(long amount, int askedBefore, String expected) {
        endpoint();
        var payment = unfinished("PROCESSING", "UNRESOLVED", askedBefore, amount, "MYR", HOUR, 0, HOUR);
        assertThat(recovery.sendAgain()).isEqualTo(1);
        publishUntil(() -> count("payments WHERE id = '" + payment.payment() + "' AND status = '" + expected + "'") == 1);
        assertFinished(payment, expected);
        assertThat(jdbc.queryForObject("SELECT evaluation_count FROM simulated_authorization_operations WHERE payment_id = ?", Long.class, payment.payment()))
                .isEqualTo(amount == 888800 ? 3 : 1);
        assertThat(count("merchant_webhook_deliveries WHERE payment_id = '" + payment.payment() + "'")).isEqualTo(1);
        assertThat(recovery.sendAgain()).isZero();
    }

    @ParameterizedTest @CsvSource({"MYR,1", "USD,0"})
    void aStoredAnswerIsAppliedAfterAMonthAndNotAskedForAgain(String currency, int webhooks) {
        endpoint();
        var payment = unfinished("PROCESSING", "APPROVED", 1, 5000, currency, 30 * DAY, 0, 30 * DAY);
        var answer = rows(List.of("simulated_authorization_operations"));
        assertThat(recovery.sendAgain()).isEqualTo(1);
        publishUntil(() -> "AUTHORIZED".equals(status(payment)));
        assertFinished(payment, "AUTHORIZED");
        assertThat(rows(List.of("simulated_authorization_operations"))).isEqualTo(answer);
        assertThat(count("merchant_webhook_deliveries WHERE payment_id = '" + payment.payment() + "'")).isEqualTo(webhooks);
    }

    /** RM7,777.00 whose third attempt an outage took. It is asked again, and then left alone. */
    @Test void aProviderThatStaysSilentIsNotTakenForARefusal() {
        var payment = unfinished("PROCESSING", "UNRESOLVED", 2, 777700, "MYR", HOUR, 0, HOUR);
        assertThat(recovery.sendAgain()).isEqualTo(1);
        publishUntil(() -> count("dead_letter_events WHERE payment_id = '" + payment.payment() + "'") == 1);
        assertThat(status(payment)).isEqualTo("PROCESSING");
        assertThat(count("consumed_events WHERE payment_id = '" + payment.payment() + "'")).isZero();
        published(payment, 2 * HOUR);
        assertNothingHappens(recovery, payment);
    }

    /** It became final, and was captured and partly refunded, after the search and before the delivery. */
    @Test void aPaymentThatIsFinalMeanwhileGetsOnlyItsMarker() {
        endpoint();
        var payment = unfinished("PROCESSING", "APPROVED", 1, 5000, "MYR", HOUR, 0, HOUR);
        assertThat(recovery.sendAgain()).isEqualTo(1);
        deliver(payment);
        capturedAndRefunded(payment);
        jdbc.update("DELETE FROM consumed_events WHERE payment_id = ?", payment.payment());
        var before = rows(UNTOUCHED);
        assertThat(status(payment)).isEqualTo("PARTIALLY_REFUNDED");
        assertThat(before.get("journals")).contains(payment.payment().toString());

        publishUntil(() -> count("consumed_events WHERE payment_id = '" + payment.payment() + "'") == 1);

        assertThat(jdbc.queryForMap("SELECT event_id, status FROM consumed_events WHERE payment_id = ?", payment.payment()))
                .isEqualTo(Map.of("event_id", payment.event(), "status", "AUTHORIZED"));
        jdbc.update("DELETE FROM consumed_events WHERE payment_id = ?", payment.payment());
        assertThat(rows(UNTOUCHED)).as("only the marker was added").isEqualTo(before);
    }

    @Test void aBrokenEventStopsAfterThreeTimesAndHoldsUpNobody() {
        var unreadable = unfinished("CREATED", "NONE", 0, 5000, "MYR", 3 * HOUR, 0, HOUR);
        jdbc.update("UPDATE payment_events_outbox SET payload = '{\"eventType\":\"PaymentInitiatedEvent\"}' WHERE id = ?", unreadable.outbox());
        var twice = unfinished("CREATED", "NONE", 0, 5000, "MYR", 2 * HOUR, 0, HOUR);
        UUID second = UUID.randomUUID();
        jdbc.update("INSERT INTO payment_events_outbox SELECT ?, aggregate_type, aggregate_id, event_type, jsonb_set(payload, '{eventId}', to_jsonb(?::text)), "
                + "headers, status, retry_count, last_error, created_at, published_at FROM payment_events_outbox WHERE id = ?", UUID.randomUUID(), second.toString(), twice.outbox());
        var healthy = unfinished("CREATED", "NONE", 0, 5000, "MYR", HOUR, 0, HOUR);

        long letters = count("dead_letter_events WHERE payment_id IS NULL");
        assertThat(recovery.sendAgain()).isEqualTo(4);
        publishUntil(() -> count("dead_letter_events WHERE payment_id IS NULL") == letters + 1 && "AUTHORIZED".equals(status(healthy)) && count("consumed_events WHERE payment_id = '" + twice.payment() + "'") == 2);

        assertFinished(healthy, "AUTHORIZED");
        assertThat(status(twice)).isEqualTo("AUTHORIZED");
        assertThat(count("simulated_authorization_operations WHERE evaluation_count = 1 AND payment_id = '" + twice.payment() + "'")).isEqualTo(1);
        assertThat(status(unreadable)).isEqualTo("CREATED");
        for (int time = 2; time <= 3; time++) {
            published(unreadable, 7 * HOUR);
            assertThat(recovery.sendAgain()).isEqualTo(1);
        }
        published(unreadable, 7 * HOUR);
        assertNothingHappens(recovery, unreadable);
    }

    // --- helpers

    /** A payment as a failure leaves it. The times count back from the database's clock, in seconds. */
    private Unfinished unfinished(String status, String answer, int asked, long amount, String currency, int age, int sentBefore, int sentAgo) {
        var it = new Unfinished(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        boolean known = !List.of("NONE", "UNRESOLVED").contains(answer);
        String code = answer.equals("APPROVED") ? "AUTH-" + it.payment().toString().substring(0, 8) : null;
        jdbc.update("INSERT INTO payments(id,merchant_id,customer_id,amount_cents,currency,status,idempotency_key,gateway_reference,failure_code,created_at) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,now() - make_interval(secs => ?))", it.payment(), merchant, customer, amount, currency, status, it.payment().toString(),
                List.of("CREATED", "PROCESSING").contains(status) ? null : code, null, age);
        if (!answer.equals("NONE")) {
            jdbc.update("INSERT INTO simulated_authorization_operations(payment_id,namespace,contract_version,merchant_id,amount_cents,currency,disposition,evaluation_count,"
                            + "authorization_code,decline_code,decline_message,failure_code,failure_message,result_at) VALUES (?,'kaipay-sim-auth-v1',1,?,?,?,?,?,?,?,?,?,?,"
                            + (known ? "now()" : "NULL") + ")", it.payment(), merchant, amount, currency, answer, asked, code,
                    answer.equals("DECLINED") ? "INSUFFICIENT_FUNDS" : null, answer.equals("DECLINED") ? "Simulated card decline: insufficient funds" : null,
                    answer.startsWith("REJECTED") ? "SIMULATED_NO_ACCEPTANCE" : null, answer.startsWith("REJECTED") ? "Simulated fatal non-retryable acquirer error" : null);
        }
        var event = mapper.createObjectNode().put("eventId", it.event().toString()).put("eventType", "PaymentInitiatedEvent").put("aggregateType", "PAYMENT")
                .put("aggregateId", it.payment().toString()).put("merchantId", merchant.toString()).put("version", 1);
        event.putObject("payload").put("paymentId", it.payment().toString()).put("merchantId", merchant.toString()).put("customerId", customer.toString())
                .put("amountCents", amount).put("currency", currency).put("idempotencyKey", it.payment().toString());
        jdbc.update("INSERT INTO payment_events_outbox(id,aggregate_type,aggregate_id,event_type,payload,status,created_at,published_at) VALUES (?,'PAYMENT',?,"
                        + "'PaymentInitiatedEvent',?::jsonb,'PUBLISHED',now() - make_interval(secs => ?),now() - make_interval(secs => ?))",
                it.outbox(), it.payment().toString(), event.toString(), age, sentAgo);
        for (int number = 1; number <= sentBefore; number++) {
            jdbc.update("INSERT INTO payment_event_resends VALUES (?,?,?,'CREATED','NONE',now() - interval '30 days',now() - interval '1 day')", it.outbox(), number, it.payment());
        }
        return it;
    }

    private void endpoint() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO merchant_webhook_endpoints(id,merchant_id,url,hostname,path,pins,key_id,secret_ref,state,created_by,reason_code) "
                + "VALUES (?,?,'https://receiver.example.test/hook','receiver.example.test','/hook',ARRAY['8.8.8.8'],?,?,'ACTIVE','synthetic-operator','TEST')",
                id, merchant, UUID.randomUUID(), "fixture_" + id.toString().replace("-", ""));
    }

    private void published(Unfinished payment, int secondsAgo) {
        jdbc.update("UPDATE payment_events_outbox SET status = 'PUBLISHED', next_attempt_at = NULL, published_at = now() - make_interval(secs => ?) WHERE id = ?",
                secondsAgo, payment.outbox());
    }

    private void assertNothingHappens(PaymentRecovery recovery, Unfinished payment) {
        var all = new ArrayList<>(UNTOUCHED);
        all.addAll(List.of("payment_events_outbox", "payment_event_resends"));
        var before = rows(all);
        assertThat(recovery.sendAgain()).isZero();
        assertThat(rows(all)).isEqualTo(before);
        assertThat(before.get("payments")).contains(payment.payment().toString());
    }

    /** One final state, one answer, the provider's code, and one marker with the original event ID. */
    private void assertFinished(Unfinished payment, String expected) {
        var stored = jdbc.queryForMap("SELECT p.status, p.gateway_reference, a.authorization_code, a.disposition FROM payments p "
                + "JOIN simulated_authorization_operations a ON a.payment_id = p.id WHERE p.id = ?", payment.payment());
        assertThat(stored).containsEntry("status", expected).containsEntry("gateway_reference", stored.get("authorization_code"))
                .containsEntry("disposition", switch (expected) { case "AUTHORIZED" -> "APPROVED"; case "FAILED" -> "REJECTED_NO_ACCEPTANCE"; default -> expected; });
        assertThat(stored.get("authorization_code") != null).isEqualTo(expected.equals("AUTHORIZED"));
        assertThat(jdbc.queryForList("SELECT event_id, status FROM consumed_events WHERE payment_id = ?", payment.payment()))
                .containsExactly(Map.of("event_id", payment.event(), "status", expected));
        assertThat(count("journals WHERE source_id = '" + payment.payment() + "'")).isZero();
    }

    private ConsumerRecord<String, String> message(Unfinished payment) {
        return new ConsumerRecord<>(TOPIC, 0, 0L, payment.payment().toString(),
                jdbc.queryForObject("SELECT payload::text FROM payment_events_outbox WHERE id = ?", String.class, payment.outbox()));
    }

    private void deliver(Unfinished payment) { consumer.processPaymentRequest(message(payment), null); }

    private void capturedAndRefunded(Unfinished payment) {
        var user = security().merchantHeaders(merchant);
        user.set("Idempotency-Key", UUID.randomUUID().toString());
        post("/v1/payments/" + payment.payment() + "/capture", null, user);
        post("/v1/payments/" + payment.payment() + "/refunds", Map.of("amountCents", 1000, "reason", "Recovery test"), user);
        // Their own events are not what this is about.
        jdbc.update("DELETE FROM payment_events_outbox WHERE event_type <> 'PaymentInitiatedEvent'");
    }

    private void post(String path, Object body, HttpHeaders user) {
        var response = http.postForEntity(path, new HttpEntity<>(body, user), String.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).as(response.getBody()).isTrue();
    }

    /** The publisher's clock is not the database's, so an event may become due a little later. */
    private void publishUntil(Callable<Boolean> done) {
        await().atMost(Duration.ofSeconds(40)).pollInterval(Duration.ofMillis(200)).until(() -> { publisher.publishPendingEvents(); return done.call(); });
    }

    private String status(Unfinished payment) { return jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, payment.payment()); }
    private Map<String, Object> row(Unfinished payment) { return new HashMap<>(jdbc.queryForMap("SELECT * FROM payment_events_outbox WHERE id = ?", payment.outbox())); }
    private List<Map<String, Object>> resends(Unfinished payment) {
        return jdbc.queryForList("SELECT * FROM payment_event_resends WHERE outbox_id = ? ORDER BY number", payment.outbox());
    }
    private long count(String fromWhere) { return jdbc.queryForObject("SELECT count(*) FROM " + fromWhere, Long.class); }
    private long deadlocks() { return postgres.getLogs().lines().filter(line -> line.contains("deadlock detected")).count(); }
    private Map<String, String> rows(List<String> tables) {
        return tables.stream().collect(Collectors.toMap(table -> table, table -> jdbc.queryForObject(
                "SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text), '[]')::text FROM " + table + " t", String.class)));
    }

    /** Waits until this many statements that mention the text wait for a lock. */
    private void blocked(int statements, String text) {
        await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                + "AND pid <> pg_backend_pid() AND cardinality(pg_blocking_pids(pid)) > 0 AND query LIKE ?", Long.class, "%" + text + "%") == statements);
    }

    private static <T> T soon(Future<T> result) {
        try { return result.get(10, TimeUnit.SECONDS); } catch (Exception failure) { throw new AssertionError("It waited or failed", failure); }
    }
    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    /** Reads what comes into the topic from now on. */
    private static KafkaConsumer<String, String> topic() {
        var reader = new KafkaConsumer<String, String>(Map.of(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA_CONTAINER.getBootstrapServers(),
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class, ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class));
        var partitions = reader.partitionsFor(TOPIC).stream().map(partition -> new TopicPartition(TOPIC, partition.partition())).toList();
        reader.assign(partitions);
        reader.seekToEnd(partitions);
        partitions.forEach(reader::position);
        return reader;
    }
    private static Map<String, Long> keys(KafkaConsumer<String, String> reader) {
        var keys = new HashMap<String, Long>();
        var end = reader.endOffsets(reader.assignment());
        while (end.entrySet().stream().anyMatch(partition -> reader.position(partition.getKey()) < partition.getValue())) {
            reader.poll(Duration.ofMillis(200)).forEach(message -> keys.merge(message.key(), 1L, Long::sum));
        }
        return keys;
    }
}
