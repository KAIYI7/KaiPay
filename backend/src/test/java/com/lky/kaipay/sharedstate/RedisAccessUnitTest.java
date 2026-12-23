package com.lky.kaipay.sharedstate;

import io.lettuce.core.RedisException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.serializer.SerializationException;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RedisAccessUnitTest {
    private final AtomicLong clock = new AtomicLong();
    private final AtomicInteger calls = new AtomicInteger();
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final RedisAccess redis = new RedisAccess(metrics, clock::get);

    private void fails(RuntimeException failure) {
        assertThatThrownBy(() -> redis.call(() -> { calls.incrementAndGet(); throw failure; }))
                .isInstanceOf(SharedStateUnavailableException.class);
    }

    @Test void afterATimeoutOrAFailedConnectionRedisIsLeftAloneForASecond() {
        for (DataAccessException failure : new DataAccessException[]{new QueryTimeoutException("test"), new RedisConnectionFailureException("test")}) {
            calls.set(0);
            fails(failure);
            clock.addAndGet(Duration.ofMillis(999).toNanos());
            fails(failure);
            assertThat(calls.get()).as("the second call did not reach Redis").isEqualTo(1);
            clock.addAndGet(Duration.ofMillis(1).toNanos());
            assertThat(redis.<String>call(() -> "back")).isEqualTo("back");
        }
        assertThat(metrics.counter("kaipay.shared.state.failures").count()).isEqualTo(4);
    }
    @Test void afterATimeoutOneRequestAtATimeAsksRedisAgain() {
        for (boolean answeredBefore : new boolean[]{true, false}) {
            var redis = new RedisAccess(metrics, clock::get);
            if (answeredBefore) redis.call(() -> "up");
            for (int i = 0; i < 2; i++) {
                assertThatThrownBy(() -> redis.call(() -> {
                    if (calls.get() > 0) assertThatThrownBy(() -> redis.call(() -> "meanwhile")).isInstanceOf(SharedStateUnavailableException.class);
                    calls.incrementAndGet();
                    throw new QueryTimeoutException("test");
                })).isInstanceOf(SharedStateUnavailableException.class);
                clock.addAndGet(Duration.ofSeconds(1).toNanos());
            }
            assertThat(calls.getAndSet(0)).as("asked again after each pause").isEqualTo(2);
            assertThat(redis.<String>call(() -> "back")).isEqualTo("back");
            assertThat(redis.<String>call(() -> redis.call(() -> "both"))).as("nobody waits for others any more").isEqualTo("both");
        }
    }
    @Test void anOldTimeoutHoldsNobodyBack() {
        fails(new QueryTimeoutException("test"));
        clock.addAndGet(Duration.ofSeconds(5).toNanos());
        assertThat(redis.<String>call(() -> redis.call(() -> "both"))).isEqualTo("both");
    }
    @Test void aPromptRefusalNeedsNoPause() {
        fails(new RedisSystemException("OOM command not allowed when used memory > 'maxmemory'", null));
        fails(new RedisException("Currently not connected. Commands are rejected."));
        assertThat(calls.get()).isEqualTo(2);
        assertThat(redis.<String>call(() -> "read")).isEqualTo("read");
    }
    @Test void beforeTheFirstAnswerRequestsGiveUpTogether() throws Exception {
        var started = new java.util.concurrent.CountDownLatch(1);
        var hanging = new java.util.concurrent.CountDownLatch(1);
        try (var threads = java.util.concurrent.Executors.newFixedThreadPool(5)) {
            var first = threads.submit(() -> fails(() -> {
                started.countDown();
                hanging.await();
                throw new QueryTimeoutException("test");
            }));
            started.await();
            var others = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 4; i++) others.add(threads.submit(() -> fails(new QueryTimeoutException("test"))));
            Thread.sleep(200);
            hanging.countDown();
            first.get();
            for (var other : others) other.get();
        }
        assertThat(calls.get()).as("only the first one waited for Redis").isEqualTo(1);
    }
    private void fails(java.util.concurrent.Callable<?> command) {
        assertThatThrownBy(() -> redis.call(() -> {
            calls.incrementAndGet();
            try { return command.call(); } catch (RuntimeException failure) { throw failure; } catch (Exception other) { throw new AssertionError(other); }
        })).isInstanceOf(SharedStateUnavailableException.class);
    }
    @Test void aMistakeInTheProgramIsNotAnOutage() {
        assertThatThrownBy(() -> redis.call(() -> { throw new SerializationException("test"); })).isInstanceOf(SerializationException.class);
        assertThat(metrics.counter("kaipay.shared.state.failures").count()).isZero();
    }
}
