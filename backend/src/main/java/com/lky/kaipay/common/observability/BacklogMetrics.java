package com.lky.kaipay.common.observability;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;

/**
 * Samples the event backlog on its own thread, so that a slow query can delay neither the outbox publisher nor a scrape.
 * The values describe the whole database: with several instances read their maximum, never their sum.
 */
@Slf4j
class BacklogMetrics {
    static final String SCHEDULER = "metricsScheduler";
    private static final long STALE_AFTER_NANOS = Duration.ofSeconds(20).toNanos();
    private static final String WAITING = """
            SELECT count(*), COALESCE(GREATEST(EXTRACT(EPOCH FROM clock_timestamp() - min(created_at)), 0), 0)
              FROM payment_events_outbox WHERE status = 'PENDING'
            """;
    // No index covers these, so they slow down as the tables grow. On their own they can't take the values above along.
    private static final String GIVEN_UP = """
            SELECT (SELECT count(*) FROM payment_events_outbox WHERE status = 'QUARANTINED'),
                   (SELECT count(*) FROM dead_letter_events)
            """;

    private final JdbcTemplate jdbc;
    private volatile Sample waiting;
    private volatile Sample givenUp;

    BacklogMetrics(DataSource dataSource, MeterRegistry registry) {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(2);
        gauge(registry, "kaipay.outbox.pending", "Events waiting to be published", null, () -> waiting, Sample::first);
        gauge(registry, "kaipay.outbox.oldest.age", "Age of the oldest waiting event", "seconds", () -> waiting, Sample::second);
        gauge(registry, "kaipay.outbox.quarantined", "Events that cannot be published unchanged", null, () -> givenUp, Sample::first);
        gauge(registry, "kaipay.dead.letters", "Consumed events that were given up", null, () -> givenUp, Sample::second);
    }

    @Scheduled(scheduler = SCHEDULER, fixedDelayString = "${kaipay.metrics.backlog-interval-ms:5000}")
    void sample() {
        waiting = read(WAITING);
        givenUp = read(GIVEN_UP);
    }

    private Sample read(String query) {
        try {
            return jdbc.queryForObject(query, (row, number) -> new Sample(row.getDouble(1), row.getDouble(2), System.nanoTime()));
        } catch (RuntimeException failure) {
            log.warn("Backlog metrics are unavailable: {}", FailureDiagnostics.summary(failure));
            return null;
        }
    }

    private static void gauge(MeterRegistry registry, String name, String description, String unit,
                              Supplier<Sample> latest, ToDoubleFunction<Sample> value) {
        // Unknown is reported as NaN: an old or invented number would hide the problem that stopped the sampling.
        Gauge.builder(name, () -> {
            Sample sample = latest.get();
            return sample == null || System.nanoTime() - sample.takenAt() > STALE_AFTER_NANOS
                    ? Double.NaN : value.applyAsDouble(sample);
        }).description(description).baseUnit(unit).register(registry);
    }

    private record Sample(double first, double second, long takenAt) {}
}
