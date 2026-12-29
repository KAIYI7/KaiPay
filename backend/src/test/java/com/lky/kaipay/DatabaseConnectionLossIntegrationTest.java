package com.lky.kaipay;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.AppenderBase;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.BreakablePostgresProxy.Break;
import com.lky.kaipay.common.event.EventEnvelope;
import com.lky.kaipay.common.observability.CorrelationContext;
import com.lky.kaipay.customer.domain.Customer;
import com.lky.kaipay.customer.repository.CustomerRepository;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.merchant.domain.MerchantStatus;
import com.lky.kaipay.merchant.repository.MerchantRepository;
import com.lky.kaipay.payment.consumer.PaymentProcessingConsumer;
import com.lky.kaipay.payment.domain.Payment;
import com.lky.kaipay.payment.domain.PaymentStatus;
import com.lky.kaipay.payment.domain.event.PaymentInitiatedEvent;
import com.lky.kaipay.payment.repository.PaymentRepository;
import com.lky.kaipay.security.SecurityHttpFixtures;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** The real listener, its retry topics and a real database whose connections break at one exact statement. */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DatabaseConnectionLossIntegrationTest extends AbstractPostgresIntegrationTest {

    private static final String TOPIC = "kaipay.connection-loss-" + UUID.randomUUID();
    private static final String READ_PAYMENT = "from payments p1_0";
    private static final String READ_ENDPOINT = "from merchant_webhook_endpoints";
    private static final String WRITE_INTENT = "insert into simulated_authorization_operations";
    /** The rollback failed on the broken connection, and its exception without SQLSTATE is all that is left. */
    private static final String ROLLBACK_FAILURE = "JpaSystemException";
    private static final String CONNECTION_FAILURE = "DataAccessResourceFailureException sqlState=08006";
    /** How many sign-ins a minute this class needs: one of the signed-in user, and four after the outages. */
    private static final int SIGN_INS = 5;
    private static final BreakablePostgresProxy PROXY = new BreakablePostgresProxy(postgres);

    @Autowired private KafkaTemplate<String, String> kafka;
    @Autowired private KafkaListenerEndpointRegistry listeners;
    @Autowired private ObjectMapper mapper;
    @Autowired private MerchantRepository merchants;
    @Autowired private CustomerRepository customers;
    @Autowired private PaymentRepository payments;
    @Autowired private TestRestTemplate http;

    /** Reaches the database without the proxy, so also while KaiPay cannot. */
    private final JdbcTemplate database = new JdbcTemplate(new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    private final String correlation = "connection-loss-" + UUID.randomUUID();
    private final List<String> log = new CopyOnWriteArrayList<>();
    private final AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
        @Override protected void append(ILoggingEvent event) {
            if (correlation.equals(event.getMDCPropertyMap().get("traceId"))) log.add(event.getFormattedMessage());
        }
    };
    private Merchant merchant;
    private Customer customer;
    private Payment payment;

    @DynamicPropertySource
    static void breakableDatabase(DynamicPropertyRegistry properties) {
        // Hikari's own property wins over spring.datasource.url, which the parent class sets.
        properties.add("spring.datasource.hikari.jdbc-url", PROXY::jdbcUrl);
        properties.add("kaipay.kafka.topics.payment-requests", () -> TOPIC);
        properties.add("spring.kafka.consumer.group-id", () -> TOPIC);
        properties.add("kaipay.security.login.peer-attempts", () -> SIGN_INS);
    }

    @BeforeEach
    void createPayment() {
        merchant = merchants.save(Merchant.builder().name("Connection Loss Merchant").apiKeyHash(correlation)
                .status(MerchantStatus.ACTIVE).build());
        customer = customers.save(Customer.builder().merchant(merchant).email(correlation + "@example.com")
                .fullName("Connection Loss Customer").build());
        payment = payments.save(Payment.builder().merchant(merchant).customer(customer).amountCents(5000L).currency("MYR")
                .status(PaymentStatus.CREATED).idempotencyKey(correlation).build());
        UUID endpoint = UUID.randomUUID();
        database.update("INSERT INTO merchant_webhook_endpoints(id,merchant_id,url,hostname,path,pins,key_id,secret_ref,state,created_by,reason_code) "
                + "VALUES (?,?,'https://receiver.example.test/hook','receiver.example.test','/hook',ARRAY['8.8.8.8'],?,?,'ACTIVE','synthetic-operator','TEST')",
                endpoint, merchant.getId(), UUID.randomUUID(), "fixture_" + endpoint.toString().replace("-", ""));
        appender.start();
        for (Class<?> type : List.of(PaymentProcessingConsumer.class, TransactionInterceptor.class)) logger(type).addAppender(appender);
    }

    @AfterEach
    void cleanUp() {
        PROXY.restore();
        for (Class<?> type : List.of(PaymentProcessingConsumer.class, TransactionInterceptor.class)) logger(type).detachAppender(appender);
        database.execute("DROP TRIGGER IF EXISTS connection_loss_refusal ON simulated_authorization_operations");
        database.execute("DROP FUNCTION IF EXISTS connection_loss_refusal()");
        for (String table : List.of("merchant_webhook_deliveries", "consumed_events", "simulated_authorization_operations", "dead_letter_events")) {
            database.update("DELETE FROM " + table + " WHERE payment_id = ?", payment.getId());
        }
        database.update("DELETE FROM merchant_webhook_endpoints WHERE merchant_id = ?", merchant.getId());
        database.update("DELETE FROM payments WHERE id = ?", payment.getId());
        database.update("DELETE FROM customers WHERE id = ?", customer.getId());
        database.update("DELETE FROM merchants WHERE id = ?", merchant.getId());
    }

    @AfterAll
    static void closeProxy() throws Exception {
        PROXY.close();
    }

    enum Loss {
        PREPARE_STATEMENT(null, READ_PAYMENT, Break.BEFORE_STATEMENT, ROLLBACK_FAILURE, "CREATED"),
        PREPARE_STATEMENT_SERVER_SHUTDOWN(null, READ_PAYMENT, Break.SERVER_SHUTDOWN, ROLLBACK_FAILURE, "CREATED"),
        // Written when the transaction commits, so no rollback of Spring follows and hides the SQLSTATE.
        PREPARE_FLUSH_SERVER_SHUTDOWN(null, WRITE_INTENT, Break.SERVER_SHUTDOWN, "JpaSystemException sqlState=57P01", "CREATED"),
        PREPARE_COMMIT_ANSWER(WRITE_INTENT, "commit", Break.ANSWER_LOST, CONNECTION_FAILURE, "PROCESSING"),
        SIMULATOR_COMMIT_ANSWER("update simulated_authorization_operations", "commit", Break.ANSWER_LOST, CONNECTION_FAILURE, "PROCESSING"),
        COMPLETE_STATEMENT(null, READ_ENDPOINT, Break.BEFORE_STATEMENT, ROLLBACK_FAILURE, "PROCESSING"),
        COMPLETE_STATEMENT_SERVER_SHUTDOWN(null, READ_ENDPOINT, Break.SERVER_SHUTDOWN, ROLLBACK_FAILURE, "PROCESSING"),
        COMPLETE_COMMIT_REQUEST("insert into consumed_events", "commit", Break.BEFORE_STATEMENT, CONNECTION_FAILURE, "PROCESSING"),
        COMPLETE_COMMIT_ANSWER("insert into consumed_events", "commit", Break.ANSWER_LOST, CONNECTION_FAILURE, "AUTHORIZED");

        private final String earlier;
        private final String statement;
        private final Break how;
        private final String failure;
        private final String committed;

        /** {@code failure} is what the consumer sees; {@code committed} is the payment's status in the database after the break. */
        Loss(String earlier, String statement, Break how, String failure, String committed) {
            this.earlier = earlier;
            this.statement = statement;
            this.how = how;
            this.failure = failure;
            this.committed = committed;
        }
    }

    @ParameterizedTest
    @EnumSource(Loss.class)
    void aBrokenConnectionIsRetriedUntilThePaymentIsFinal(Loss loss) throws Exception {
        var before = records();
        var broken = PROXY.breakAt(loss.earlier, loss.statement, loss.how);
        UUID event = sendInitiation();
        assertThat(broken.await(20, TimeUnit.SECONDS)).as("the connection broke").isTrue();
        assertThat(status()).as("what the database committed before the break").isEqualTo(loss.committed);
        var decided = authorizationCodes();
        PROXY.restore();

        assertThat(recordsSince(before)).as("two deliveries, no dead letter")
                .isEqualTo(Map.of(TOPIC, 1L, TOPIC + "-retry-1000", 1L, TOPIC + "-retry-2000", 0L, TOPIC + "-dlt", 0L));
        assertThat(log.stream().filter(line -> line.contains("overridden by rollback exception")).count())
                .as("the rollback failed too").isEqualTo(loss.failure.equals(ROLLBACK_FAILURE) ? 1 : 0);
        assertThat(log.stream().filter(line -> line.startsWith("Authorization ")).toList()).singleElement().asString()
                .endsWith(": " + loss.failure);

        var operation = database.queryForMap("SELECT * FROM simulated_authorization_operations WHERE payment_id = ?", payment.getId());
        assertThat(operation).containsEntry("disposition", "APPROVED").containsEntry("evaluation_count", 1L);
        assertThat(authorizationCodes()).as("an authorization decided before the break is kept").containsAll(decided);
        assertThat(decided).hasSize(loss.name().startsWith("PREPARE") ? 0 : 1);
        assertThat(database.queryForMap("SELECT * FROM payments WHERE id = ?", payment.getId()))
                .containsEntry("status", "AUTHORIZED").containsEntry("gateway_reference", operation.get("authorization_code"))
                .containsEntry("version", payment.getVersion() + 2);
        assertThat(database.queryForList("SELECT event_id, status FROM consumed_events WHERE payment_id = ?", payment.getId()))
                .containsExactly(Map.of("event_id", event, "status", "AUTHORIZED"));
        assertThat(database.queryForList("SELECT event_type, source_event_id FROM merchant_webhook_deliveries WHERE payment_id = ?", payment.getId()))
                .containsExactly(Map.of("event_type", "payment.authorized", "source_event_id", event));
        assertThat(rows("dead_letter_events")).isZero();
    }

    @Test
    void anotherFailureOfTheDatabaseIsNotRetried() throws Exception {
        database.execute("CREATE FUNCTION connection_loss_refusal() RETURNS trigger LANGUAGE plpgsql AS "
                + "$$ BEGIN RAISE EXCEPTION 'refused by the test'; END $$");
        database.execute("CREATE TRIGGER connection_loss_refusal BEFORE INSERT ON simulated_authorization_operations FOR EACH ROW "
                + "WHEN (NEW.payment_id = '" + payment.getId() + "') EXECUTE FUNCTION connection_loss_refusal()");
        var before = records();
        sendInitiation();

        assertThat(recordsSince(before)).as("one delivery, then the dead letters")
                .isEqualTo(Map.of(TOPIC, 1L, TOPIC + "-retry-1000", 0L, TOPIC + "-retry-2000", 0L, TOPIC + "-dlt", 1L));
        assertThat(log).filteredOn(line -> line.contains("processing error")).singleElement().asString()
                .startsWith("Fatal event processing error").endsWith("JpaSystemException sqlState=P0001");
        assertThat(status()).isEqualTo("CREATED");
        assertThat(rows("dead_letter_events")).isEqualTo(1);
        assertThat(rows("consumed_events")).isZero();
        assertThat(rows("merchant_webhook_deliveries")).isZero();
    }

    @Test
    void aSignedInRequestGets503WhileItsUserCannotBeChecked() throws Exception {
        // Apache's client, which is on the classpath, would repeat the request by itself and hide the first answer.
        http.getRestTemplate().setRequestFactory(new SimpleClientHttpRequestFactory());
        var browser = security().login(security().provision("ADMIN", true));
        var broken = PROXY.breakAt(null, "from demo_users", Break.BEFORE_STATEMENT);
        var response = me(browser);
        // The proxy counts only after it has cut the connections, so the answer may be here first.
        assertThat(broken.await(20, TimeUnit.SECONDS)).as("the connection broke").isTrue();
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(503);
        assertThat(mapper.readTree(response.getBody()).path("code").asText()).isEqualTo("TEMPORARILY_UNAVAILABLE");
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("5");
        assertThat(response.getHeaders().get("Set-Cookie")).isNull();

        PROXY.restore();
        // Hikari may still hand out a dead connection that it used less than half a second ago.
        Awaitility.await("the same session").atMost(Duration.ofSeconds(40)).until(() -> me(browser).getStatusCode().value() == 200);
    }

    @Test
    void aSignInThatCannotBeCheckedIsNotAWrongPassword() throws Exception {
        // Repeats no request, and unlike the simple client it can read the body of a 401.
        http.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
        var account = security().provision("ADMIN", true);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        var diagnostics = (Logger) LoggerFactory.getLogger("com.lky.kaipay.security.SecurityDiagnostics");
        diagnostics.addAppender(events);
        var everything = new ListAppender<ILoggingEvent>();
        everything.start();
        var root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        root.addAppender(everything);
        try {
            for (int attempt = 0; attempt <= SIGN_INS; attempt++) {
                var broken = PROXY.breakAt(null, "from demo_users", attempt < 3 ? Break.BEFORE_STATEMENT : Break.SERVER_SHUTDOWN);
                var response = signIn(attempt % 2 == 0 ? account.username() : "nobody", account.password());
                assertThat(broken.await(20, TimeUnit.SECONDS)).as("the connection broke").isTrue();
                PROXY.restore();
                assertThat(response.getStatusCode().value()).as("attempt %d: %s", attempt, response.getBody()).isEqualTo(503);
                assertThat(answer(response)).isEqualTo("TEMPORARILY_UNAVAILABLE: KaiPay is temporarily unavailable; try again in a few seconds");
                assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("5");
                assertThat(response.getHeaders().get("Set-Cookie")).isNull();
                // Hikari may still hand out a dead connection that it used less than half a second ago.
                Awaitility.await("the database is back").atMost(Duration.ofSeconds(40)).ignoreExceptions().until(() -> payments.count() > 0);
            }
            assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage).hasSize(SIGN_INS + 1)
                    .containsOnly("Security event=LOGIN_UNAVAILABLE operation=login outcome=unavailable actorId=- merchantId=-");

            var wrong = signIn(account.username(), "wrong");
            var unknown = signIn("nobody", "wrong");
            assertThat(List.of(wrong.getStatusCode().value(), unknown.getStatusCode().value())).containsExactly(401, 401);
            assertThat(answer(unknown)).isEqualTo(answer(wrong)).startsWith("UNAUTHORIZED: ");
            assertThat(signIn("no\0body", "wrong").getStatusCode().value()).as("a name that PostgreSQL refuses is no outage").isEqualTo(401);
            assertThat(signIn(account.username(), account.password()).getStatusCode().value()).as("no outage was counted").isEqualTo(204);
        } finally {
            diagnostics.detachAppender(events);
            root.detachAppender(everything);
        }
        // One line for each lookup that failed, and none for a wrong password or an unknown user.
        assertThat(everything.list).filteredOn(event -> event.getLoggerName().endsWith(".SecurityConfiguration"))
                .extracting(ILoggingEvent::getFormattedMessage).hasSize(SIGN_INS + 2)
                .allMatch(line -> line.matches("The user of a sign-in could not be looked up: "
                        + "(DataAccessResourceFailureException sqlState=(08006|57P01)|DataIntegrityViolationException sqlState=22021)"))
                .last().asString().endsWith("22021");
        assertThat(everything.list).extracting(event -> event.getFormattedMessage() + (event.getThrowableProxy() == null ? ""
                        : ThrowableProxyUtil.asString(event.getThrowableProxy()))).as("no SQL and no credentials in any log")
                .noneMatch(entry -> entry.contains("demo_users") || entry.contains(account.username()) || entry.contains(account.password()));
    }

    private ResponseEntity<String> signIn(String username, String password) {
        var browser = new SecurityHttpFixtures.Browser();
        security().refresh(browser);
        return security().loginResponse(username, password, browser);
    }

    private String answer(ResponseEntity<String> response) throws Exception {
        var error = mapper.readTree(response.getBody());
        return error.path("code").asText() + ": " + error.path("message").asText();
    }

    private ResponseEntity<String> me(SecurityHttpFixtures.Browser browser) {
        return http.exchange("/v1/auth/me", HttpMethod.GET, new HttpEntity<>(browser.headers()), String.class);
    }

    private UUID sendInitiation() throws Exception {
        UUID event = UUID.randomUUID();
        var envelope = EventEnvelope.<PaymentInitiatedEvent>builder().eventId(event).eventType("PaymentInitiatedEvent")
                .aggregateType("PAYMENT").aggregateId(payment.getId().toString()).merchantId(merchant.getId())
                .payload(PaymentInitiatedEvent.fromPayment(payment)).build();
        var record = new ProducerRecord<>(TOPIC, payment.getId().toString(), mapper.writeValueAsString(envelope));
        record.headers().add(CorrelationContext.HEADER_NAME, correlation.getBytes(StandardCharsets.US_ASCII));
        kafka.send(record).get(5, TimeUnit.SECONDS);
        return event;
    }

    private String status() {
        return database.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, payment.getId());
    }

    private List<String> authorizationCodes() {
        return database.queryForList("SELECT authorization_code FROM simulated_authorization_operations "
                + "WHERE payment_id = ? AND authorization_code IS NOT NULL", String.class, payment.getId());
    }

    private long rows(String table) {
        return database.queryForObject("SELECT count(*) FROM " + table + " WHERE payment_id = ?", Long.class, payment.getId());
    }

    /** What each topic received since then, as soon as the listeners have finished with all of it. */
    private Map<String, Long> recordsSince(Map<String, Long> before) {
        var finished = Awaitility.await().atMost(Duration.ofSeconds(40)).pollInterval(Duration.ofMillis(200))
                .until(this::recordsIfFinished, records -> !records.isEmpty() && !records.equals(before));
        return finished.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,
                topic -> topic.getValue() - before.getOrDefault(topic.getKey(), 0L)));
    }

    private Map<String, Long> records() {
        return Awaitility.await().atMost(Duration.ofSeconds(40)).until(this::recordsIfFinished, records -> !records.isEmpty());
    }

    /** Empty while a listener still has something to do. */
    private Map<String, Long> recordsIfFinished() throws Exception {
        try (var admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA_CONTAINER.getBootstrapServers()))) {
            // Offsets before ends: a listener passes a record on before it commits, so nothing in between is missed.
            Map<TopicPartition, Long> done = new HashMap<>();
            for (var listener : listeners.getAllListenerContainers()) {
                admin.listConsumerGroupOffsets(listener.getGroupId()).partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS)
                        .forEach((partition, offset) -> { if (offset != null) done.put(partition, offset.offset()); });
            }
            var topics = listeners.getAllListenerContainers().stream()
                    .flatMap(listener -> List.of(listener.getContainerProperties().getTopics()).stream()).toList();
            var partitions = admin.describeTopics(topics).allTopicNames().get(5, TimeUnit.SECONDS).values().stream()
                    .flatMap(topic -> topic.partitions().stream().map(p -> new TopicPartition(topic.name(), p.partition())))
                    .collect(Collectors.toMap(Function.identity(), partition -> OffsetSpec.latest()));
            Map<String, Long> records = new TreeMap<>();
            for (var end : admin.listOffsets(partitions).all().get(5, TimeUnit.SECONDS).entrySet()) {
                if (done.getOrDefault(end.getKey(), 0L) < end.getValue().offset()) return Map.of();
                records.merge(end.getKey().topic(), end.getValue().offset(), Long::sum);
            }
            return records;
        }
    }

    private static Logger logger(Class<?> type) {
        return (Logger) LoggerFactory.getLogger(type);
    }
}
