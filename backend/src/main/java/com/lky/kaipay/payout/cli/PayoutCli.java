package com.lky.kaipay.payout.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.payout.service.PayoutService;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.PrintStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Explicit operator command for simulated payouts; not an endpoint, scheduler or startup task.
 *
 * <pre>
 * create [--cutoff &lt;instant&gt;]                       default: the latest 00:00 Asia/Kuala_Lumpur at least 5 minutes ago
 * settle --cutoff &lt;instant&gt; [--fail &lt;payoutId&gt;]...    PENDING payouts of the cycle become PAID, named ones FAILED
 * </pre>
 *
 * The database connection comes from DB_URL, DB_USERNAME and DB_PASSWORD. Output is a JSON summary of identifiers,
 * statuses and amounts only. Exit status: 0 done; 1 something was not done (an ERROR outcome, a payout named with
 * --fail that was already complete, or the command could not run), re-run to continue; 2 refused before any change.
 */
public final class PayoutCli {

    static final ZoneId CYCLE_ZONE = ZoneId.of("Asia/Kuala_Lumpur");
    static final Duration CUTOFF_GRACE = Duration.ofMinutes(5);
    static final String USAGE = "Usage: create [--cutoff <ISO-8601 instant>] | "
            + "settle --cutoff <ISO-8601 instant> [--fail <payoutId>]...";

    private PayoutCli() {
    }

    public static void main(String[] args) {
        int status = execute(args, List.of(), Clock.systemUTC(), System.out, System.err);
        if (status != 0) {
            System.exit(status);
        }
    }

    record Command(String name, Instant cutoff, Set<UUID> failIds) {
    }

    static final class UsageException extends Exception {
        UsageException() {
            super(null, null, false, false);
        }
    }

    /** Returns 0 when everything asked was done, 1 when something was not done, 2 when refused before any change. */
    static int execute(String[] args, List<String> contextProperties, Clock clock, PrintStream out, PrintStream err) {
        Command command;
        try {
            command = parse(args, clock);
        } catch (UsageException usage) {
            err.println(USAGE);
            err.println("The cutoff must be a whole second at least 5 minutes in the past.");
            return 2;
        }
        // Only the JSON summary reaches stdout: anything else that prints there (for example developer tooling that
        // logs before Spring Boot configures logging) is sent to stderr while the command runs. The redirect is
        // JVM-wide, which is fine for this single-threaded command.
        PrintStream stdout = System.out;
        System.setOut(System.err);
        try (ConfigurableApplicationContext context = start(contextProperties)) {
            PayoutService payouts = context.getBean(PayoutService.class);
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("command", command.name());
            summary.put("cutoff", command.cutoff().toString());
            boolean incomplete;
            if (command.name().equals("create")) {
                var outcomes = payouts.createPayouts(command.cutoff());
                incomplete = outcomes.stream().anyMatch(o -> o.result() == PayoutService.CreateResult.ERROR);
                summary.put("outcomes", outcomes.stream().map(PayoutCli::view).toList());
            } else {
                List<PayoutService.SettleOutcome> outcomes;
                try {
                    outcomes = payouts.settle(command.cutoff(), command.failIds());
                } catch (IllegalArgumentException refused) {
                    err.println("Settle refused: every --fail payout must belong to the cycle. Nothing was changed.");
                    return 2;
                }
                incomplete = outcomes.stream().anyMatch(o -> o.result() == PayoutService.SettleResult.ERROR
                        || (o.result() == PayoutService.SettleResult.ALREADY_PAID && command.failIds().contains(o.payoutId())));
                summary.put("outcomes", outcomes.stream().map(PayoutCli::view).toList());
            }
            out.println(new ObjectMapper().writeValueAsString(summary));
            if (incomplete) {
                err.println("Some payouts were not done; see the outcomes. Committed payouts are kept; re-run the same command to retry.");
                return 1;
            }
            return 0;
        } catch (Exception failure) {
            // Never render exception messages, SQL, row values or credentials.
            err.println("Payout command did not complete. Committed payouts are kept; re-run the same command to continue.");
            return 1;
        } finally {
            System.setOut(stdout);
        }
    }

    static Command parse(String[] args, Clock clock) throws UsageException {
        if (args.length == 0 || !(args[0].equals("create") || args[0].equals("settle"))) {
            throw new UsageException();
        }
        Instant cutoff = null;
        Set<UUID> fail = new LinkedHashSet<>();
        for (int i = 1; i < args.length; i += 2) {
            if (i + 1 >= args.length) {
                throw new UsageException();
            }
            String value = args[i + 1];
            try {
                switch (args[i]) {
                    case "--cutoff" -> {
                        if (cutoff != null) {
                            throw new UsageException();
                        }
                        cutoff = Instant.parse(value);
                    }
                    case "--fail" -> {
                        if (!args[0].equals("settle") || !fail.add(UUID.fromString(value))) {
                            throw new UsageException();
                        }
                    }
                    default -> throw new UsageException();
                }
            } catch (DateTimeParseException | IllegalArgumentException invalid) {
                throw new UsageException();
            }
        }
        Instant latest = clock.instant().minus(CUTOFF_GRACE);
        if (cutoff == null) {
            if (args[0].equals("settle")) {
                throw new UsageException();
            }
            cutoff = latest.atZone(CYCLE_ZONE).toLocalDate().atStartOfDay(CYCLE_ZONE).toInstant();
        }
        if (cutoff.getNano() != 0 || cutoff.isAfter(latest)) {
            throw new UsageException();
        }
        return new Command(args[0], cutoff, Set.copyOf(fail));
    }

    static ConfigurableApplicationContext start(List<String> contextProperties) {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("spring.main.banner-mode", "off");
        properties.put("spring.jmx.enabled", "false");
        properties.put("spring.jpa.open-in-view", "false");
        properties.put("spring.datasource.hikari.maximum-pool-size", "2");
        properties.put("spring.datasource.hikari.minimum-idle", "0");
        // Never wait indefinitely behind another transaction: a timed-out merchant is reported and retried later.
        properties.put("spring.datasource.hikari.connection-init-sql",
                "SET lock_timeout = '10s'; SET statement_timeout = '120s'");
        // Keep stdout to the JSON summary: framework and application logs never reach the console.
        properties.put("logging.threshold.console", "OFF");
        for (String property : contextProperties) {
            int split = property.indexOf('=');
            if (!property.startsWith("--") || split < 0) {
                throw new IllegalArgumentException("Context properties must be --name=value");
            }
            properties.put(property.substring(2, split), property.substring(split + 1));
        }
        // Developer tooling on a run classpath would otherwise restart this command's main() in a new thread.
        if (System.getProperty("spring.devtools.restart.enabled") == null) {
            System.setProperty("spring.devtools.restart.enabled", "false");
        }
        return new SpringApplicationBuilder(PayoutCliContext.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .logStartupInfo(false)
                .registerShutdownHook(false)
                .run(properties.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new));
    }

    private static Map<String, Object> view(PayoutService.CreateOutcome outcome) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("merchantId", outcome.merchantId().toString());
        view.put("result", outcome.result().name());
        if (outcome.payoutId() != null) {
            view.put("payoutId", outcome.payoutId().toString());
        }
        if (outcome.amountCents() != null) {
            view.put("amountCents", outcome.amountCents());
            view.put("currency", "MYR");
        }
        view.put("itemCount", outcome.itemCount());
        if (outcome.reason() != null) {
            view.put("reason", outcome.reason());
        }
        return view;
    }

    private static Map<String, Object> view(PayoutService.SettleOutcome outcome) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("payoutId", outcome.payoutId().toString());
        view.put("merchantId", outcome.merchantId().toString());
        view.put("result", outcome.result().name());
        view.put("amountCents", outcome.amountCents());
        view.put("currency", "MYR");
        if (outcome.reason() != null) {
            view.put("reason", outcome.reason());
        }
        return view;
    }
}
