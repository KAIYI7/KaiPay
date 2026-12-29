package com.lky.kaipay.integration;

import com.lky.kaipay.BreakablePostgresProxy;
import com.lky.kaipay.BreakablePostgresProxy.Break;
import com.lky.kaipay.outbox.service.OutboxEventPublisher;
import com.lky.kaipay.payment.recovery.PaymentRecovery;
import com.lky.kaipay.webhook.delivery.LocalWebhookReceiver;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The database goes away at one exact statement and stays away until all three attempts are used up. Everything is real:
 * the API, the outbox, Kafka with its retry topics, PostgreSQL, and a merchant's server that receives the callbacks.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PaymentRecoveryOutageIntegrationTest extends AbstractMerchantIntegrationTest {
    private static final String TOPIC = "kaipay.recovery-outage-" + UUID.randomUUID();
    private static final LocalWebhookReceiver RECEIVER = LocalWebhookReceiver.SHARED;
    private static final BreakablePostgresProxy PROXY = new BreakablePostgresProxy(postgres);

    @Autowired private OutboxEventPublisher publisher;
    @Autowired private KafkaListenerEndpointRegistry listeners;
    /** Reaches the database without the proxy, so also while KaiPay cannot. */
    private final JdbcTemplate database = new JdbcTemplate(new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    private UUID payment;

    @DynamicPropertySource static void configure(DynamicPropertyRegistry properties) {
        RECEIVER.configure(properties);
        // Hikari's own property wins over spring.datasource.url, which the parent class sets.
        properties.add("spring.datasource.hikari.jdbc-url", PROXY::jdbcUrl);
        // The attempts only have to fail, not to wait 30 seconds each.
        properties.add("spring.datasource.hikari.connection-timeout", () -> 1000);
        properties.add("kaipay.kafka.topics.payment-requests", () -> TOPIC);
        properties.add("spring.kafka.consumer.group-id", () -> TOPIC);
    }

    @BeforeEach void prepare() {
        // Recovery and the publisher look at the whole database, also at what another suite left behind.
        database.update("DELETE FROM payment_event_resends");
        database.update("DELETE FROM payment_events_outbox");
        RECEIVER.reset();
        String callback = SETTINGS + "/callback";
        var request = data(browser(HttpMethod.POST, callback, Map.of("url", RECEIVER.origin() + "/hook"), shopUser));
        data(browser(HttpMethod.POST, "/v1/admin/callbacks/" + request.path("id").asText() + "/approve", null, security().adminHeaders()));
        var secret = data(browser(HttpMethod.POST, callback + "/secret", null, shopUser));
        RECEIVER.trust(secret.path("keyId").asText(), secret.path("secret").asText());
        assertThat(data(browser(HttpMethod.POST, callback + "/activate", null, shopUser)).path("activated").asBoolean()).isTrue();
        payment = UUID.fromString(data(pay(shopUser, shop, UUID.randomUUID().toString())).path("id").asText());
    }

    @AfterEach void clean() {
        PROXY.restore();
        database.update("DELETE FROM payment_event_resends");
        for (String table : List.of("consumed_events", "dead_letter_events", "simulated_authorization_operations")) {
            database.update("DELETE FROM " + table + " WHERE payment_id = ?", payment);
        }
    }

    @AfterAll static void closeProxy() throws Exception { PROXY.close(); }

    enum Outage {
        BEFORE_THE_PAYMENT_IS_PREPARED(null, "from payments p1_0", Break.BEFORE_STATEMENT, "CREATED", null),
        BEFORE_THE_PROVIDER_ANSWERS(null, "update simulated_authorization_operations", Break.BEFORE_STATEMENT, "PROCESSING", "UNRESOLVED"),
        AFTER_THE_PROVIDER_ANSWERED("update simulated_authorization_operations", "commit", Break.ANSWER_LOST, "PROCESSING", "APPROVED"),
        // The marker is written in the same transaction. The webhook worker reads this table too, but writes no marker.
        BEFORE_THE_PAYMENT_IS_FINISHED("insert into consumed_events", "from merchant_webhook_endpoints", Break.BEFORE_STATEMENT, "PROCESSING", "APPROVED");

        private final String earlier;
        private final String statement;
        private final Break how;
        private final String status;
        private final String answer;

        /** {@code status} and {@code answer} are what the outage leaves behind. */
        Outage(String earlier, String statement, Break how, String status, String answer) {
            this.earlier = earlier;
            this.statement = statement;
            this.how = how;
            this.status = status;
            this.answer = answer;
        }
    }

    @ParameterizedTest @EnumSource(Outage.class)
    void aPaymentThatUsedUpItsAttemptsIsFinishedOnce(Outage outage) throws Exception {
        // The event must be in Kafka and marked as published before the database goes away.
        MessageListenerContainer listener = listeners.getAllListenerContainers().stream()
                .filter(container -> List.of(container.getContainerProperties().getTopics()).contains(TOPIC)).findFirst().orElseThrow();
        listener.pause();
        await().atMost(Duration.ofSeconds(20)).until(listener::isContainerPaused);
        await().atMost(Duration.ofSeconds(20)).until(() -> publisher.publishPendingEvents() == 1);
        long letters = letters();
        var broken = PROXY.breakAt(outage.earlier, outage.statement, outage.how);
        listener.resume();
        assertThat(broken.await(30, TimeUnit.SECONDS)).as("the database went away").isTrue();
        await("all three attempts failed").atMost(Duration.ofSeconds(60)).until(() -> letters() > letters);
        PROXY.restore();
        await("the dead letter").atMost(Duration.ofSeconds(60)).until(() -> rows("dead_letter_events") == 1);
        assertThat(database.queryForObject("SELECT retry_count FROM dead_letter_events WHERE payment_id = ?", Integer.class, payment)).isEqualTo(2);

        // Today's end without recovery: nothing is on its way any more.
        String code = code();
        assertThat(status()).isEqualTo(outage.status);
        assertThat(database.queryForList("SELECT disposition FROM simulated_authorization_operations WHERE payment_id = ?", String.class, payment))
                .isEqualTo(outage.answer == null ? List.of() : List.of(outage.answer));
        assertThat(code != null).isEqualTo("APPROVED".equals(outage.answer));
        assertThat(rows("consumed_events") + rows("merchant_webhook_deliveries")).isZero();
        var recovery = new PaymentRecovery(jdbc, 3);
        assertThat(recovery.sendAgain()).as("only just sent").isZero();

        database.update("UPDATE payment_events_outbox SET published_at = published_at - interval '10 minutes' WHERE aggregate_id = ?", payment.toString());
        assertThat(recovery.sendAgain()).isEqualTo(1);
        await().atMost(Duration.ofSeconds(40)).until(() -> { publisher.publishPendingEvents(); return "AUTHORIZED".equals(status()); });

        var operation = database.queryForMap("SELECT * FROM simulated_authorization_operations WHERE payment_id = ?", payment);
        assertThat(operation).containsEntry("disposition", "APPROVED").containsEntry("evaluation_count", 1L);
        assertThat(code()).isEqualTo(operation.get("authorization_code"));
        if (code != null) assertThat(code()).as("the answer from before the outage").isEqualTo(code);
        assertThat(database.queryForObject("SELECT gateway_reference FROM payments WHERE id = ?", String.class, payment)).isEqualTo(code());
        assertThat(database.queryForList("SELECT event_id::text FROM consumed_events WHERE payment_id = ?", String.class, payment)).as("the original event")
                .isEqualTo(database.queryForList("SELECT payload->>'eventId' FROM payment_events_outbox WHERE aggregate_id = ?", String.class, payment.toString()));

        for (int i = 0; i < 2; i++) data(browser(HttpMethod.POST, "/v1/payments/" + payment + "/capture", null, shopUser));
        await().atMost(Duration.ofSeconds(20)).until(() -> database.queryForObject(
                "SELECT count(*) FROM merchant_webhook_deliveries WHERE payment_id = ? AND state = 'DELIVERED'", Long.class, payment) == 2);
        assertThat(RECEIVER.events()).allMatch(LocalWebhookReceiver.Received::genuine)
                .extracting(event -> event.json().path("type").asText()).containsExactlyInAnyOrder("payment.authorized", "payment.captured");
        assertThat(database.queryForList("SELECT e.entry_type, sum(e.amount_cents)::bigint AS total FROM journals j JOIN ledger_entries e ON e.journal_id = j.id "
                + "WHERE j.merchant_id = ? GROUP BY e.entry_type ORDER BY e.entry_type", shop.merchantId()))
                .containsExactly(Map.of("entry_type", "CREDIT", "total", 1000L), Map.of("entry_type", "DEBIT", "total", 1000L));
        assertThat(database.queryForObject("SELECT count(*) FROM journals WHERE merchant_id = ?", Long.class, shop.merchantId())).isEqualTo(1);
        assertThat(rows("dead_letter_events")).isEqualTo(1);
        assertThat(rows("payment_event_resends")).isEqualTo(1);
        assertThat(recovery.sendAgain()).isZero();
    }

    private String status() { return database.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, payment); }
    private String code() {
        return database.queryForObject("SELECT max(authorization_code) FROM simulated_authorization_operations WHERE payment_id = ?", String.class, payment);
    }
    private long rows(String table) {
        return database.queryForObject("SELECT count(*) FROM " + table + " WHERE payment_id = ?", Long.class, payment);
    }

    /** The messages in the dead-letter topic. */
    private long letters() throws Exception {
        try (var admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA_CONTAINER.getBootstrapServers()))) {
            var partitions = admin.describeTopics(List.of(TOPIC + "-dlt")).allTopicNames().get(5, TimeUnit.SECONDS).get(TOPIC + "-dlt").partitions().stream()
                    .collect(Collectors.toMap(partition -> new TopicPartition(TOPIC + "-dlt", partition.partition()),
                            partition -> OffsetSpec.latest()));
            return admin.listOffsets(partitions).all().get(5, TimeUnit.SECONDS).values().stream().mapToLong(end -> end.offset()).sum();
        }
    }
}
