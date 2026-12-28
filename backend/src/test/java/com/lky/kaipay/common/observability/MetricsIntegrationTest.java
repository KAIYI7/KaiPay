package com.lky.kaipay.common.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.AbstractPostgresIntegrationTest;
import com.lky.kaipay.payment.consumer.PaymentProcessingConsumer;
import com.lky.kaipay.payment.service.AuthorizationDelivery;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The real metrics profile on its own port, against real PostgreSQL and Kafka. */
@ActiveProfiles("metrics")
@TestPropertySource(properties = {"management.server.port=0", "kaipay.metrics.backlog-interval-ms=200",
        "spring.kafka.listener.auto-startup=false"}) // Events that other suites left behind must not be timed here.
@DirtiesContext
class MetricsIntegrationTest extends AbstractPostgresIntegrationTest {
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    @Value("${local.management.port}") private int managementPort;
    @LocalServerPort private int applicationPort;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper mapper;
    @Autowired private PaymentProcessingConsumer consumer;
    @Autowired private ThreadPoolTaskScheduler taskScheduler;
    @Autowired private PlatformTransactionManager transactions;
    private final UUID merchant = UUID.randomUUID(), customer = UUID.randomUUID(), payment = UUID.randomUUID();
    private final UUID waitingEvent = UUID.randomUUID();

    @BeforeEach void fixture() {
        jdbc.update("INSERT INTO merchants(id,name,api_key_hash,status) VALUES (?,'Metrics fixture',?,'ACTIVE')", merchant, merchant.toString());
        jdbc.update("INSERT INTO customers(id,merchant_id,email,full_name) VALUES (?,?,'metrics@example.test','Metrics')", customer, merchant);
        jdbc.update("INSERT INTO payments(id,merchant_id,customer_id,amount_cents,currency,status,idempotency_key) VALUES (?,?,?,5000,'MYR','CREATED',?)",
                payment, merchant, customer, payment.toString());
    }

    @AfterEach void cleanup() {
        jdbc.update("DELETE FROM payment_events_outbox WHERE id=?", waitingEvent);
        jdbc.update("DELETE FROM consumed_events WHERE payment_id=?", payment);
        jdbc.update("DELETE FROM simulated_authorization_operations WHERE payment_id=?", payment);
        jdbc.update("DELETE FROM payments WHERE id=?", payment);
        jdbc.update("DELETE FROM customers WHERE id=?", customer);
        jdbc.update("DELETE FROM merchants WHERE id=?", merchant);
    }

    @Test void onlyTheMetricsAnswerOnTheManagementPort() throws Exception {
        var metrics = management("GET", "/actuator/prometheus");
        assertThat(metrics.statusCode()).isEqualTo(200);
        assertThat(metrics.headers().firstValue("Content-Type").orElseThrow()).startsWith("text/plain");
        for (String path : new String[]{"/actuator", "/actuator/health", "/actuator/env", "/actuator/prometheus/other",
                "/v1/auth/csrf", "/v1/payments", "/"}) {
            var response = management("GET", path);
            assertThat(response.statusCode()).as(path).isEqualTo(403);
            assertThat(response.headers().firstValue("Set-Cookie")).as(path).isEmpty();
        }
        // The application's own rules would answer the sign-in and sign-out forms here too.
        for (String path : new String[]{"/actuator/prometheus", "/v1/auth/login", "/v1/auth/logout"}) {
            assertThat(management("POST", path).statusCode()).as(path).isEqualTo(403);
        }
        assertThat(management("DELETE", "/actuator/prometheus").statusCode()).isEqualTo(403);
    }

    @Test void theApplicationPortServesNoMetrics() throws Exception {
        assertThat(send(applicationPort, "GET", "/actuator/prometheus").statusCode()).isEqualTo(401);
        var signedIn = security().adminHeaders();
        var request = HttpRequest.newBuilder(uri(applicationPort, "/actuator/prometheus"))
                .header("Cookie", signedIn.getFirst("Cookie")).build();
        assertThat(CLIENT.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
    }

    @Test void exportsOnlyListedNamesAndNoIdentifiers() throws Exception {
        var account = security().provision("MERCHANT", true, merchant);
        var headers = security().login(account).headers();
        var read = HttpRequest.newBuilder(uri(applicationPort, "/v1/payments/" + payment))
                .header("Cookie", headers.getFirst("Cookie")).header("X-Merchant-Id", merchant.toString()).build();
        assertThat(CLIENT.send(read, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
        send(applicationPort, "GET", "/v1/unknown/" + payment);
        consumer.processPaymentRequest(initiated(UUID.randomUUID()), null);

        String scrape = scrape();
        Set<String> families = new TreeSet<>();
        for (String line : scrape.split("\n")) if (line.startsWith("# TYPE ")) families.add(line.split(" ")[2]);
        assertThat(families).contains("http_server_requests_seconds", "kaipay_authorization_duration_seconds",
                "kaipay_outbox_pending", "kaipay_outbox_oldest_age_seconds", "kaipay_outbox_quarantined",
                "kaipay_dead_letters", "hikaricp_connections_active", "process_cpu_usage", "jvm_memory_used_bytes");
        assertThat(families).allMatch(name -> name.matches("http_server_requests_seconds(_max)?"
                + "|kaipay_authorization_duration_seconds(_max)?|kaipay_outbox_(pending|oldest_age_seconds|quarantined)"
                + "|kaipay_dead_letters|kafka_consumer_fetch_manager_records_lag|hikaricp_connections.*"
                + "|process_cpu_usage|jvm_memory_used_bytes|jvm_gc_pause_seconds(_max)?"));
        assertThat(scrape).contains("uri=\"/v1/payments/{id}\"")
                .doesNotContain(merchant.toString(), customer.toString(), payment.toString(), account.id().toString(),
                        account.username(), "127.0.0.1", "example.test");
        assertThat(Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-").matcher(scrape).find()).isFalse();
    }

    @Test void onePaymentIsTimedOnceHoweverOftenItsEventArrives() throws Exception {
        double before = authorized();
        var event = initiated(UUID.randomUUID());
        consumer.processPaymentRequest(event, null);
        consumer.processPaymentRequest(event, null);
        consumer.processPaymentRequest(initiated(UUID.randomUUID()), null);
        assertThat(authorized() - before).isEqualTo(1);
    }

    @Test void aBlockedSampleReportsNoValueAndDelaysNothingElse() throws Exception {
        jdbc.update("INSERT INTO payment_events_outbox(id,aggregate_type,aggregate_id,event_type,payload,created_at) "
                + "VALUES (?,'PAYMENT','metrics-test','PaymentCapturedEvent','{}',now() - interval '90 seconds')", waitingEvent);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(value("kaipay_outbox_pending")).isGreaterThanOrEqualTo(1);
            assertThat(value("kaipay_outbox_oldest_age_seconds")).isGreaterThanOrEqualTo(90);
        });
        new TransactionTemplate(transactions).executeWithoutResult(lock -> {
            jdbc.execute("LOCK TABLE dead_letter_events IN ACCESS EXCLUSIVE MODE");
            await().atMost(Duration.ofSeconds(15)).until(() -> Double.isNaN(value("kaipay_dead_letters")));
            // The outbox publisher runs on this scheduler's only thread. Each blocked sample lasts two seconds, so these
            // three seconds include the start of one: a shared thread would make some task wait for almost all of it.
            long end = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (System.nanoTime() < end) {
                assertThat(taskScheduler.submit(() -> "ran")).succeedsWithin(1, TimeUnit.SECONDS);
                LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
            }
            await().atMost(Duration.ofSeconds(1)).until(() -> value("kaipay_outbox_pending") >= 1);
        });
        await().atMost(Duration.ofSeconds(10)).until(() -> value("kaipay_dead_letters") >= 0);
    }

    private ConsumerRecord<String, String> initiated(UUID eventId) throws Exception {
        var root = mapper.createObjectNode().put("eventId", eventId.toString())
                .put("eventType", AuthorizationDelivery.EVENT_TYPE).put("version", 1);
        root.set("payload", mapper.createObjectNode().put("paymentId", payment.toString()).put("amountCents", 5000).put("currency", "MYR"));
        return new ConsumerRecord<>("metrics-test", 0, 0, payment.toString(), mapper.writeValueAsString(root));
    }
    private double authorized() throws Exception {
        return value("kaipay_authorization_duration_seconds_count{outcome=\"authorized\"}");
    }
    private double value(String series) throws Exception {
        return scrape().lines().filter(line -> line.startsWith(series + " ")).findFirst()
                .map(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1))).orElseThrow();
    }
    private String scrape() throws Exception { return management("GET", "/actuator/prometheus").body(); }
    private HttpResponse<String> management(String method, String path) throws Exception { return send(managementPort, method, path); }
    private static HttpResponse<String> send(int port, String method, String path) throws Exception {
        return CLIENT.send(HttpRequest.newBuilder(uri(port, path)).method(method, HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }
    private static URI uri(int port, String path) { return URI.create("http://127.0.0.1:" + port + path); }
}
