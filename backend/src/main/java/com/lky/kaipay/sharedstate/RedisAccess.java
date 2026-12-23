package com.lky.kaipay.sharedstate;

import com.lky.kaipay.common.observability.FailureDiagnostics;
import io.lettuce.core.RedisException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Every Redis call goes through here. A failure becomes one exception, and the callers decide what it means. After a
 * timeout Redis is left alone for a second: otherwise every request would hold its thread until its own timeout.
 */
final class RedisAccess {
    private static final Logger LOG = LoggerFactory.getLogger(RedisAccess.class);
    private static final long PAUSE = Duration.ofSeconds(1).toNanos();
    private static final long WARN_EVERY = Duration.ofSeconds(30).toNanos();

    private final Counter failures;
    private final LongSupplier ticker;
    private final AtomicReference<Long> lastTimeout = new AtomicReference<>();
    private final AtomicReference<Long> lastWarning = new AtomicReference<>();
    private volatile boolean reached;

    RedisAccess(MeterRegistry registry, LongSupplier ticker) {
        this.failures = Counter.builder("kaipay.shared.state.failures")
                .description("Redis calls that failed, or were skipped just after a timeout").register(registry);
        this.ticker = ticker;
    }

    /** A value that cannot be stored is a programming error. Its SerializationException passes through unchanged. */
    <T> T call(Supplier<T> command) {
        if (reached) return attempt(command);
        // Spring Data opens the first connection under a lock, where each waiting request would run into its own timeout.
        // Those that wait here instead give up together after the first one.
        synchronized (this) { return attempt(command); }
    }

    private <T> T attempt(Supplier<T> command) {
        if (within(lastTimeout.get(), PAUSE)) throw failed("Redis did not answer a moment ago", null);
        try {
            T answer = command.get();
            reached = true;
            return answer;
        } catch (DataAccessException | RedisException failure) {
            // A refusal, for example because the memory is full, came at once and needs no pause.
            if (failure instanceof DataAccessResourceFailureException || failure instanceof QueryTimeoutException) {
                lastTimeout.set(ticker.getAsLong());
            }
            Long warned = lastWarning.get();
            if (!within(warned, WARN_EVERY) && lastWarning.compareAndSet(warned, ticker.getAsLong())) {
                LOG.warn("Shared state is not available: {}", FailureDiagnostics.summary(failure));
            }
            throw failed("Redis could not be used", failure);
        }
    }

    private SharedStateUnavailableException failed(String reason, Throwable cause) {
        failures.increment();
        return new SharedStateUnavailableException(reason, cause);
    }

    private boolean within(Long moment, long nanos) { return moment != null && ticker.getAsLong() - moment < nanos; }
}
