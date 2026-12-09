package com.lky.kaipay.payout.cli;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PayoutCliUnitTest {

    // 2026-12-09 10:00 in Kuala Lumpur (UTC+8).
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-09T02:00:00Z"), ZoneOffset.UTC);

    @Test
    void createDefaultsToTheLatestKualaLumpurMidnight() throws Exception {
        PayoutCli.Command command = PayoutCli.parse(new String[]{"create"}, CLOCK);
        assertThat(command.name()).isEqualTo("create");
        assertThat(command.cutoff()).isEqualTo(Instant.parse("2026-12-08T16:00:00Z"));
        assertThat(command.failIds()).isEmpty();
    }

    @Test
    void justAfterMidnightTheDefaultIsThePreviousMidnightUntilTheGracePasses() throws Exception {
        Clock early = Clock.fixed(Instant.parse("2026-12-08T16:03:00Z"), ZoneOffset.UTC); // 00:03 in KL
        assertThat(PayoutCli.parse(new String[]{"create"}, early).cutoff()).isEqualTo(Instant.parse("2026-12-07T16:00:00Z"));
        Clock later = Clock.fixed(Instant.parse("2026-12-08T16:05:00Z"), ZoneOffset.UTC);
        assertThat(PayoutCli.parse(new String[]{"create"}, later).cutoff()).isEqualTo(Instant.parse("2026-12-08T16:00:00Z"));
    }

    @Test
    void settleTakesACutoffAndPayoutsToFail() throws Exception {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        PayoutCli.Command command = PayoutCli.parse(new String[]{"settle", "--cutoff", "2026-12-08T16:00:00Z",
                "--fail", a.toString(), "--fail", b.toString()}, CLOCK);
        assertThat(command.cutoff()).isEqualTo(Instant.parse("2026-12-08T16:00:00Z"));
        assertThat(command.failIds()).isEqualTo(Set.of(a, b));
    }

    @Test
    void rejectsAmbiguousOrUnsafeArguments() {
        String id = UUID.randomUUID().toString();
        for (String[] args : List.of(
                new String[]{},
                new String[]{"pay"},
                new String[]{"settle"},
                new String[]{"create", "--cutoff"},
                new String[]{"create", "--cutoff", "yesterday"},
                new String[]{"create", "--cutoff", "2026-12-08T16:00:00.5Z"},
                new String[]{"create", "--cutoff", "2026-12-09T01:56:00Z"},
                new String[]{"create", "--cutoff", "2026-12-08T16:00:00Z", "--cutoff", "2026-12-07T16:00:00Z"},
                new String[]{"create", "--fail", id},
                new String[]{"settle", "--cutoff", "2026-12-08T16:00:00Z", "--fail", "not-a-uuid"},
                new String[]{"settle", "--cutoff", "2026-12-08T16:00:00Z", "--fail", id, "--fail", id},
                new String[]{"settle", "--cutoff", "2026-12-08T16:00:00Z", "--verbose", "yes"})) {
            assertThatThrownBy(() -> PayoutCli.parse(args, CLOCK)).as(String.join(" ", args))
                    .isInstanceOf(PayoutCli.UsageException.class);
        }
    }

    @Test
    void aUsageErrorPrintsOnlyTheFixedUsageAndStartsNothing() {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int status = PayoutCli.execute(new String[]{"create", "--cutoff", "secret-looking-value"}, List.of(), CLOCK,
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        assertThat(status).isEqualTo(2);
        assertThat(out.toString(StandardCharsets.UTF_8)).isEmpty();
        assertThat(err.toString(StandardCharsets.UTF_8)).startsWith("Usage:").doesNotContain("secret-looking-value");
    }
}
