package com.lky.kaipay.payout.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.outbox.service.OutboxEventPublisher;
import com.lky.kaipay.payment.consumer.PaymentProcessingConsumer;
import com.lky.kaipay.payout.AbstractPayoutIntegrationTest;
import com.lky.kaipay.payout.service.PayoutService;
import com.lky.kaipay.webhook.delivery.WebhookWorker;
import org.junit.jupiter.api.Test;
import org.springframework.boot.logging.LoggingSystemProperty;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

class PayoutCliIntegrationTest extends AbstractPayoutIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String LOGGING_SYSTEM = "org.springframework.boot.logging.LoggingSystem";
    private static final String CONSOLE_THRESHOLD = LoggingSystemProperty.CONSOLE_THRESHOLD.getEnvironmentVariableName();

    private List<String> database(String... extra) {
        List<String> properties = new ArrayList<>(List.of("--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword()));
        properties.addAll(List.of(extra));
        return properties;
    }

    /**
     * In this JVM, a command context must not reconfigure or clean up the test JVM's logging when it starts and
     * closes; stdout purity is checked in a child JVM instead. Spring Boot also keeps the command's console threshold
     * as a system property, which would silence every application context that a later test class starts.
     */
    private static <T> T inThisJvm(Supplier<T> action) {
        Map<String, String> previous = new HashMap<>();
        for (String property : List.of(LOGGING_SYSTEM, CONSOLE_THRESHOLD)) {
            previous.put(property, System.getProperty(property));
        }
        System.setProperty(LOGGING_SYSTEM, "none");
        try {
            return action.get();
        } finally {
            previous.forEach((property, value) -> {
                if (value == null) {
                    System.clearProperty(property);
                } else {
                    System.setProperty(property, value);
                }
            });
        }
    }

    private record Run(int status, String out, String err) {
    }

    private Run cli(List<String> properties, String... args) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int status = inThisJvm(() -> PayoutCli.execute(args, properties, Clock.systemUTC(),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8)));
        return new Run(status, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private Run cli(String... args) {
        return cli(database(), args);
    }

    private static Map<String, String> results(Run run) throws Exception {
        Map<String, String> byMerchant = new HashMap<>();
        for (JsonNode outcome : JSON.readTree(run.out()).path("outcomes")) {
            byMerchant.put(outcome.path("merchantId").asText(), outcome.path("result").asText());
        }
        return byMerchant;
    }

    @Test
    void theCommandContextHasNoWebServerListenerSchedulerOrWorker() {
        inThisJvm(() -> {
            try (var context = PayoutCli.start(database())) {
                assertThat(context.getBean(PayoutService.class)).isNotNull();
                assertThat(context).isNotInstanceOf(WebServerApplicationContext.class);
                assertThat(context.getBeanNamesForType(OutboxEventPublisher.class)).isEmpty();
                assertThat(context.getBeanNamesForType(WebhookWorker.class)).isEmpty();
                assertThat(context.getBeanNamesForType(PaymentProcessingConsumer.class)).isEmpty();
                assertThat(context.getBeanNamesForType(ScheduledAnnotationBeanPostProcessor.class)).isEmpty();
                assertThat(context.getBeanNamesForType(org.springframework.kafka.config.KafkaListenerEndpointRegistry.class)).isEmpty();
                assertThat(context.getBeanNamesForType(org.flywaydb.core.Flyway.class)).isEmpty();
            }
            return null;
        });
    }

    @Test
    void theCommandDoesNotSwitchOffTheConsoleOfThisJvm() {
        inThisJvm(() -> {
            try (var context = PayoutCli.start(database())) {
                assertThat(context.isActive()).isTrue();
                assertThat(System.getProperty(CONSOLE_THRESHOLD)).isEqualTo("OFF");
            }
            return null;
        });
        assertThat(System.getProperty(CONSOLE_THRESHOLD)).isNotEqualTo("OFF");
    }

    @Test
    void createThenSettleReportOutcomesAndExitCodes() throws Exception {
        Merchant paid = merchant("CLI paid");
        Merchant failed = merchant("CLI failed");
        capture(paid, 10_000, T0.plusSeconds(10));
        capture(failed, 6_000, T0.plusSeconds(10));
        Instant cutoff = T0.plusSeconds(100);

        Run create = cli("create", "--cutoff", cutoff.toString());
        assertThat(create.status()).as(create.err()).isZero();
        assertThat(create.err()).isEmpty();
        JsonNode summary = JSON.readTree(create.out());
        assertThat(summary.path("command").asText()).isEqualTo("create");
        assertThat(summary.path("cutoff").asText()).isEqualTo(cutoff.toString());
        UUID failedPayout = null;
        UUID paidPayout = null;
        for (JsonNode outcome : summary.path("outcomes")) {
            assertThat(outcome.path("result").asText()).isEqualTo("CREATED");
            assertThat(outcome.path("currency").asText()).isEqualTo("MYR");
            UUID payout = UUID.fromString(outcome.path("payoutId").asText());
            if (outcome.path("merchantId").asText().equals(failed.getId().toString())) {
                failedPayout = payout;
                assertThat(outcome.path("amountCents").asLong()).isEqualTo(captureNet(6_000));
            } else {
                paidPayout = payout;
            }
        }
        assertThat(failedPayout).isNotNull();
        assertThat(paidPayout).isNotNull();

        // A --fail payout outside the cycle refuses the whole settle with no change.
        Run refused = cli("settle", "--cutoff", cutoff.toString(), "--fail", UUID.randomUUID().toString());
        assertThat(refused.status()).isEqualTo(2);
        assertThat(refused.out()).isEmpty();
        assertThat(refused.err()).startsWith("Settle refused:");
        assertThat(jdbc.queryForList("SELECT DISTINCT status FROM payouts", String.class)).containsExactly("PENDING");

        Run settle = cli("settle", "--cutoff", cutoff.toString(), "--fail", failedPayout.toString());
        assertThat(settle.status()).as(settle.err()).isZero();
        List<String> settled = new ArrayList<>();
        JSON.readTree(settle.out()).path("outcomes").forEach(o -> settled.add(o.path("result").asText()));
        assertThat(settled).containsExactlyInAnyOrder("PAID", "FAILED");
        assertThat(payout(failedPayout)).containsEntry("status", "FAILED");
        assertInvariants();

        // Nothing left to do; asking to fail a payout that was already paid is reported as not done.
        assertThat(JSON.readTree(cli("settle", "--cutoff", cutoff.toString()).out()).path("outcomes")).isEmpty();
        Run late = cli("settle", "--cutoff", cutoff.toString(), "--fail", paidPayout.toString());
        assertThat(late.status()).isEqualTo(1);
        assertThat(JSON.readTree(late.out()).path("outcomes").get(0).path("result").asText()).isEqualTo("ALREADY_PAID");
        assertThat(payout(paidPayout)).containsEntry("status", "PAID");
    }

    @Test
    void aMerchantBehindALockTimesOutAloneAndARerunFinishesIt() throws Exception {
        Merchant blocked = merchant("CLI blocked");
        Merchant free = merchant("CLI free");
        capture(blocked, 10_000, T0.plusSeconds(10));
        capture(free, 20_000, T0.plusSeconds(10));
        Instant cutoff = T0.plusSeconds(100);
        UUID account = jdbc.queryForObject("SELECT id FROM accounts WHERE merchant_id = ? AND account_type = 'LIABILITY'",
                UUID.class, blocked.getId());

        Run first;
        try (Connection holder = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            holder.setAutoCommit(false);
            try (var lock = holder.prepareStatement("SELECT 1 FROM accounts WHERE id = ? FOR UPDATE")) {
                lock.setObject(1, account);
                lock.execute();
            }
            first = cli(database("--spring.datasource.hikari.connection-init-sql="
                            + "SET lock_timeout = '300ms'; SET statement_timeout = '120s'"),
                    "create", "--cutoff", cutoff.toString());
            holder.rollback();
        }
        assertThat(first.status()).isEqualTo(1);
        assertThat(first.err()).startsWith("Some payouts were not done");
        assertThat(results(first)).containsEntry(blocked.getId().toString(), "ERROR").containsEntry(free.getId().toString(), "CREATED");
        // The reason is a category only: a lock timeout (SQLSTATE 55P03) is worth a retry.
        JsonNode error = null;
        for (JsonNode outcome : JSON.readTree(first.out()).path("outcomes")) {
            if (outcome.path("result").asText().equals("ERROR")) {
                error = outcome;
            }
        }
        assertThat(error).isNotNull();
        assertThat(error.path("reason").asText()).endsWith("sqlState=55P03").doesNotContain(" FROM ").doesNotContain("accounts");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payouts WHERE merchant_id = ?", Long.class, blocked.getId())).isZero();
        assertInvariants();

        Run rerun = cli("create", "--cutoff", cutoff.toString());
        assertThat(rerun.status()).isZero();
        assertThat(results(rerun)).containsEntry(blocked.getId().toString(), "CREATED").containsEntry(free.getId().toString(), "EXISTING");
        assertInvariants();
    }

    @Test
    void theRealCommandPrintsExactlyOneJsonLineAndNothingElse() throws Exception {
        Merchant merchant = merchant("CLI stdout");
        capture(merchant, 10_000, T0.plusSeconds(10));
        Instant cutoff = T0.plusSeconds(100);
        Child child = child(PayoutCli.class, "create", "--cutoff", cutoff.toString());
        assertThat(child.status()).as(child.err()).isZero();
        // Developer tooling on the test classpath may log to stderr; it must never carry connection details.
        assertThat(child.err()).doesNotContain(postgres.getPassword()).doesNotContain(postgres.getJdbcUrl());
        List<String> lines = child.out().lines().toList();
        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst()).doesNotContain(postgres.getPassword()).doesNotContain(postgres.getJdbcUrl());
        assertThat(results(new Run(0, lines.getFirst(), ""))).containsEntry(merchant.getId().toString(), "CREATED");
    }

    @Test
    void aHaltAfterCreateLeavesPendingPayoutsThatSettleFinishes() throws Exception {
        Merchant merchant = merchant("CLI crash create");
        capture(merchant, 10_000, T0.plusSeconds(10));
        Instant cutoff = T0.plusSeconds(100);
        Child halted = child(PayoutCliCrashChild.class, cutoff.toString(), "AFTER_CREATE");
        assertThat(halted.status()).as(halted.err()).isEqualTo(19);
        assertThat(jdbc.queryForList("SELECT status FROM payouts", String.class)).containsExactly("PENDING");
        assertInvariants();

        assertThat(cli("settle", "--cutoff", cutoff.toString()).status()).isZero();
        assertThat(jdbc.queryForList("SELECT status FROM payouts", String.class)).containsExactly("PAID");
        assertInvariants();
    }

    @Test
    void aHaltPartWayThroughSettleKeepsTheCommittedPayoutAndARerunFinishesTheRest() throws Exception {
        Merchant a = merchant("CLI crash settle A");
        Merchant b = merchant("CLI crash settle B");
        capture(a, 10_000, T0.plusSeconds(10));
        capture(b, 20_000, T0.plusSeconds(10));
        Instant cutoff = T0.plusSeconds(100);
        assertThat(cli("create", "--cutoff", cutoff.toString()).status()).isZero();

        Child halted = child(PayoutCliCrashChild.class, cutoff.toString(), "MID_SETTLE");
        assertThat(halted.status()).as(halted.err()).isEqualTo(19);
        assertThat(jdbc.queryForList("SELECT status FROM payouts ORDER BY status", String.class)).containsExactly("PAID", "PENDING");
        assertInvariants();

        JsonNode rerun = JSON.readTree(cli("settle", "--cutoff", cutoff.toString()).out());
        assertThat(rerun.path("outcomes")).hasSize(1);
        assertThat(jdbc.queryForList("SELECT status FROM payouts", String.class)).containsExactly("PAID", "PAID");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM journals WHERE source_type = 'SETTLEMENT'", Long.class)).isEqualTo(4);
        assertInvariants();
    }

    private record Child(int status, String out, String err) {
    }

    /** Runs a main class in a new JVM; the database credentials travel in the environment, not the command line. */
    private Child child(Class<?> main, String... args) throws Exception {
        Path out = Files.createTempFile("payout-child", ".out");
        Path err = Files.createTempFile("payout-child", ".err");
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")), main.getName()));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectOutput(out.toFile()).redirectError(err.toFile());
        builder.environment().put("DB_URL", postgres.getJdbcUrl());
        builder.environment().put("DB_USERNAME", postgres.getUsername());
        builder.environment().put("DB_PASSWORD", postgres.getPassword());
        Process process = builder.start();
        try {
            assertThat(process.waitFor(90, TimeUnit.SECONDS)).isTrue();
            return new Child(process.exitValue(), Files.readString(out), Files.readString(err));
        } finally {
            process.destroyForcibly();
            Files.deleteIfExists(out);
            Files.deleteIfExists(err);
        }
    }
}
