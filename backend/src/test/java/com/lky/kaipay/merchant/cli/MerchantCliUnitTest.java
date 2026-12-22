package com.lky.kaipay.merchant.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MerchantCliUnitTest {

    private static final String ID = " --merchant 11111111-1111-1111-1111-111111111111";
    private static final String BY = " --operator ok --reason TEST";

    private record Run(int status, String out, String err) {
    }

    private static Run run(Map<String, String> environment, String... args) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int status = MerchantCli.execute(args, environment, Duration.ofSeconds(1),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Run(status, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    /** Refused while reading the arguments: with no database configured, anything that got further would exit 1. */
    @ParameterizedTest
    @ValueSource(strings = {
            "", "delete" + ID + BY, "CREATE --name Shop" + BY,
            "create" + BY, "create --name" + BY, "create --name --allow-duplicate-name" + BY, "create --name Shop --operator ok", "create --name Shop --reason TEST",
            "create --name Shop --name Shop" + BY, "create --name Shop --allow-duplicate-name --allow-duplicate-name" + BY,
            "create --name Shop" + BY + " extra", "create --name Shop" + BY + " --from ACTIVE",
            "create --name Shop --operator a.b --reason TEST", "create --name Shop --operator ok --reason test",
            "suspend" + BY, "suspend --merchant 1-1-1-1-1" + BY, "suspend --merchant not-a-uuid" + BY,
            "suspend" + ID + BY + " --from ACTIVE", "suspend" + ID + BY + " --allow-duplicate-name",
            "reactivate" + ID + BY, "reactivate" + ID + " --from ACTIVE" + BY, "reactivate" + ID + " --from suspended" + BY,
            "deactivate" + ID + BY, "deactivate" + ID + " --from INACTIVE" + BY, "deactivate" + ID + " --from CLOSED" + BY,
            "revoke-keys" + BY, "revoke-keys" + ID, "revoke-keys" + ID + BY + " --from ACTIVE", "revoke-keys --merchant 1-1-1-1-1" + BY})
    void refusesInvalidArgumentsWithUsageBeforeConnecting(String line) {
        Run run = run(Map.of(), line.isEmpty() ? new String[0] : line.split(" "));
        assertThat(run.status()).isEqualTo(2);
        assertThat(run.out()).isEmpty();
        assertThat(run.err().strip()).isEqualToNormalizingNewlines(MerchantCli.USAGE);
    }

    @Test
    void refusesABlankName() {
        assertThat(run(Map.of(), "create", "--name", "  ", "--operator", "ok", "--reason", "TEST").status()).isEqualTo(2);
    }

    @Test
    void reportsAnUnusableDatabaseWithoutItsSettings() {
        for (Map<String, String> environment : List.of(Map.<String, String>of(),
                Map.of("DB_URL", "jdbc:unknown://host-marker/db", "DB_USERNAME", "user-marker", "DB_PASSWORD", "password-marker"))) {
            Run run = run(environment, "create", "--name", "Shop", "--operator", "ok", "--reason", "TEST");
            assertThat(run.status()).isEqualTo(1);
            assertThat(run.out()).isEmpty();
            assertThat(run.err()).contains("did not complete").doesNotContain("marker", "Exception", "DB_");
        }
    }
}
