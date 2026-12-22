package com.lky.kaipay.merchant.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.AbstractPostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class MerchantCliIntegrationTest extends AbstractPostgresIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PREFIX = "CLI test ";

    @Autowired private JdbcTemplate jdbc;
    @TempDir private Path directory;

    @AfterEach
    void cleanup() {
        String mine = "(SELECT id FROM merchants WHERE name LIKE '" + PREFIX + "%')";
        jdbc.update("DELETE FROM merchant_integration_keys");
        jdbc.update("DELETE FROM merchant_integrations");
        jdbc.update("DELETE FROM merchant_status_events WHERE merchant_id IN " + mine);
        jdbc.update("DELETE FROM customers WHERE merchant_id IN " + mine);
        jdbc.update("DELETE FROM merchants WHERE name LIKE '" + PREFIX + "%'");
    }

    private record Run(int status, String out, String err) {
        JsonNode json() throws Exception {
            assertThat(out.strip().lines()).hasSize(1);
            return JSON.readTree(out);
        }
    }

    private static Map<String, String> environment() {
        return Map.of("DB_URL", postgres.getJdbcUrl(), "DB_USERNAME", postgres.getUsername(), "DB_PASSWORD", postgres.getPassword());
    }

    private static Run cli(String... args) {
        return cli(Duration.ofSeconds(10), args);
    }

    private static Run cli(Duration lockTimeout, String... args) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int status = MerchantCli.execute(args, environment(), lockTimeout,
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Run(status, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private List<String> history(UUID merchant) {
        return jdbc.query("SELECT * FROM merchant_status_events WHERE merchant_id = ? ORDER BY id",
                (row, index) -> row.getString("from_status") + ">" + row.getString("to_status") + " "
                        + row.getString("actor") + " " + row.getString("reason_code"), merchant);
    }

    @Test
    void anOperatorCreatesAndChangesAMerchant() throws Exception {
        Run created = cli("create", "--name", PREFIX + "Warung & Co", "--operator", "first-op", "--reason", "DEMO_SETUP");
        assertThat(created.status()).isZero();
        assertThat(created.err()).isEmpty();
        assertThat(created.json().path("result").asText()).isEqualTo("CREATED");
        assertThat(created.json().path("status").asText()).isEqualTo("ACTIVE");
        UUID merchant = UUID.fromString(created.json().path("merchantId").asText());
        UUID customer = UUID.fromString(created.json().path("customerId").asText());
        assertThat(jdbc.queryForObject("SELECT merchant_id FROM customers WHERE id = ?", UUID.class, customer)).isEqualTo(merchant);

        String id = merchant.toString();
        Run suspended = cli("suspend", "--merchant", id, "--operator", "second-op", "--reason", "RISK_REVIEW");
        assertThat(suspended.status()).isZero();
        assertThat(suspended.json()).isEqualTo(JSON.readTree("{\"command\":\"suspend\",\"result\":\"CHANGED\",\"merchantId\":\""
                + id + "\",\"status\":\"SUSPENDED\"}"));
        // Repeating it is refused and shows why; nothing is written.
        Run repeated = cli("suspend", "--merchant", id, "--operator", "second-op", "--reason", "RISK_REVIEW");
        assertThat(repeated.status()).isEqualTo(2);
        assertThat(repeated.json().path("result").asText()).isEqualTo("STATUS_MISMATCH");
        assertThat(repeated.json().path("status").asText()).isEqualTo("SUSPENDED");
        assertThat(repeated.err()).contains("nothing was changed");

        assertThat(cli("deactivate", "--merchant", id, "--from", "SUSPENDED", "--operator", "op", "--reason", "CLOSED").status()).isZero();
        // Lifting a suspension cannot reopen a merchant that was closed meanwhile.
        assertThat(cli("reactivate", "--merchant", id, "--from", "SUSPENDED", "--operator", "op", "--reason", "CLEARED").status())
                .isEqualTo(2);
        assertThat(cli("reactivate", "--merchant", id, "--from", "INACTIVE", "--operator", "op", "--reason", "REOPENED").status()).isZero();
        assertThat(history(merchant)).containsExactly("null>ACTIVE first-op DEMO_SETUP", "ACTIVE>SUSPENDED second-op RISK_REVIEW",
                "SUSPENDED>INACTIVE op CLOSED", "INACTIVE>ACTIVE op REOPENED");
    }

    @Test
    void anExistingNameIsRefusedUnlessAllowed() throws Exception {
        String name = PREFIX + "Twice";
        String merchant = cli("create", "--name", name, "--operator", "op", "--reason", "TEST").json().path("merchantId").asText();

        Run repeated = cli("create", "--name", name.toUpperCase(), "--operator", "op", "--reason", "TEST");
        assertThat(repeated.status()).isEqualTo(2);
        assertThat(repeated.json().path("result").asText()).isEqualTo("NAME_EXISTS");
        assertThat(repeated.json().path("existing")).hasSize(1);
        assertThat(repeated.json().path("existing").get(0).path("merchantId").asText()).isEqualTo(merchant);
        assertThat(repeated.json().path("existing").get(0).path("customerId").asText()).isNotEmpty();

        assertThat(cli("create", "--allow-duplicate-name", "--name", name, "--operator", "op", "--reason", "TEST").status()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM merchants WHERE name = ?", Long.class, name)).isEqualTo(2);
    }

    @Test
    void anOperatorRevokesAllKeysOfOneMerchantWhateverItsStatus() throws Exception {
        UUID user = security().provision("MERCHANT", true).id();
        var keys = new HashMap<String, String>();
        for (String name : List.of("Keys", "Untouched")) {
            JsonNode created = cli("create", "--name", PREFIX + name, "--operator", "op", "--reason", "TEST").json();
            String merchant = created.path("merchantId").asText();
            keys.put(name, merchant);
            UUID integration = UUID.randomUUID();
            jdbc.update("INSERT INTO merchant_integrations VALUES (?, ?::uuid, ?::uuid, ?, now())", integration, merchant,
                    created.path("customerId").asText(), user);
            for (int i = 0; i < 2; i++) {
                jdbc.update("INSERT INTO merchant_integration_keys (key_id, integration_id, secret_sha256, created_by, created_at) VALUES "
                        + "('m_' || substr(md5(random()::text), 1, 16), ?, sha256(random()::text::bytea), ?, now())", integration, user);
            }
        }
        String merchant = keys.get("Keys");
        cli("suspend", "--merchant", merchant, "--operator", "op", "--reason", "TEST");

        Run revoked = cli("revoke-keys", "--merchant", merchant, "--operator", "first-op", "--reason", "USER_LEFT");
        assertThat(revoked.status()).as(revoked.err()).isZero();
        assertThat(revoked.json().path("result").asText()).isEqualTo("REVOKED");
        assertThat(revoked.json().path("keyIds")).hasSize(2);
        assertThat(jdbc.queryForList("SELECT DISTINCT revoked_operator || ' ' || revoke_reason FROM merchant_integration_keys k "
                + "JOIN merchant_integrations i ON i.id = k.integration_id WHERE i.merchant_id = ?::uuid", String.class, merchant))
                .containsExactly("first-op USER_LEFT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM merchant_integration_keys WHERE revoked_at IS NULL", Long.class))
                .as("the other merchant's keys").isEqualTo(2);

        Run repeated = cli("revoke-keys", "--merchant", merchant, "--operator", "first-op", "--reason", "USER_LEFT");
        assertThat(repeated.status()).isEqualTo(2);
        assertThat(repeated.json().path("result").asText()).isEqualTo("NO_ACTIVE_KEYS");
        Run unknown = cli("revoke-keys", "--merchant", UUID.randomUUID().toString(), "--operator", "op", "--reason", "TEST");
        assertThat(unknown.status()).isEqualTo(2);
        assertThat(unknown.json().path("result").asText()).isEqualTo("NOT_FOUND");
    }

    @Test
    void anUnknownMerchantIsRefused() throws Exception {
        Run run = cli("suspend", "--merchant", UUID.randomUUID().toString(), "--operator", "op", "--reason", "TEST");
        assertThat(run.status()).isEqualTo(2);
        assertThat(run.json().path("result").asText()).isEqualTo("NOT_FOUND");
        assertThat(run.json().has("status")).isFalse();
    }

    @Test
    void aHeldMerchantRowMakesTheCommandFailInsteadOfWaiting() throws Exception {
        UUID merchant = UUID.fromString(cli("create", "--name", PREFIX + "Held", "--operator", "op", "--reason", "TEST")
                .json().path("merchantId").asText());
        try (var holder = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            holder.setAutoCommit(false);
            try (var statement = holder.prepareStatement("SELECT 1 FROM merchants WHERE id = ? FOR NO KEY UPDATE")) {
                statement.setObject(1, merchant);
                statement.execute();
            }
            long started = System.nanoTime();
            Run run = cli(Duration.ofMillis(200), "suspend", "--merchant", merchant.toString(), "--operator", "op", "--reason", "TEST");
            assertThat(run.status()).isEqualTo(1);
            // The lock timeout ended it, not the 30-second statement timeout.
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(15));
            assertThat(run.out()).isEmpty();
            assertThat(run.err()).contains("did not complete").doesNotContain("lock", "SQL", "Exception");
            holder.rollback();
        }
        assertThat(history(merchant)).hasSize(1);
    }

    /** The real entry point: credentials travel in the environment, and stdout holds nothing but the result. */
    @Test
    void theCommandPrintsOnlyItsResultAndReturnsItsExitCode() throws Exception {
        String name = PREFIX + "Child";
        Run created = child(environment(), "create", "--name", name, "--operator", "op", "--reason", "TEST");
        assertThat(created.status()).as(created.err()).isZero();
        assertThat(created.json().path("result").asText()).isEqualTo("CREATED");
        assertThat(created.err()).isEmpty();
        assertThat(child(environment(), "create", "--name", name, "--operator", "op", "--reason", "TEST").status()).isEqualTo(2);

        // A wrong password, and a malformed URL, which the driver itself would log in full.
        for (Map<String, String> wrong : List.of(Map.of("DB_PASSWORD", "wrong-marker"),
                Map.of("DB_URL", "jdbc:postgresql://127.0.0.1:1?password=url-marker"))) {
            var environment = new HashMap<>(environment());
            environment.putAll(wrong);
            Run failed = child(environment, "create", "--name", PREFIX + "Never", "--operator", "op", "--reason", "TEST");
            assertThat(failed.status()).isEqualTo(1);
            assertThat(failed.out()).isEmpty();
            assertThat(failed.err().strip().lines()).hasSize(1);
            assertThat(failed.err()).contains("did not complete").doesNotContain("marker", "password", "jdbc:", "Exception");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM merchants WHERE name LIKE '" + PREFIX + "%'", Long.class)).isEqualTo(1);
    }

    private Run child(Map<String, String> environment, String... args) throws Exception {
        Path out = directory.resolve("out");
        Path err = directory.resolve("err");
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")), MerchantCli.class.getName()));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectOutput(out.toFile()).redirectError(err.toFile());
        builder.environment().putAll(environment);
        Process process = builder.start();
        try {
            assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
            return new Run(process.exitValue(), Files.readString(out), Files.readString(err));
        } finally {
            process.destroyForcibly();
        }
    }
}
