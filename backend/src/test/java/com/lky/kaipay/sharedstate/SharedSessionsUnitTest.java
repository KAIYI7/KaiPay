package com.lky.kaipay.sharedstate;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.session.MapSession;
import org.springframework.session.SessionRepository;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Which failed saves the browser must hear about. */
class SharedSessionsUnitTest {
    private final Map<String, MapSession> stored = new ConcurrentHashMap<>();
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private RuntimeException failure;
    private final AtomicLong clock = new AtomicLong();
    private final SharedSessions<MapSession> sessions = new SharedSessions<>(new SessionRepository<>() {
        @Override public MapSession createSession() { return new MapSession(); }
        @Override public void save(MapSession session) {
            if (failure != null) throw failure;
            stored.put(session.getId(), new MapSession(session));
        }
        @Override public MapSession findById(String id) {
            if (failure != null) throw failure;
            return stored.containsKey(id) ? new MapSession(stored.get(id)) : null;
        }
        @Override public void deleteById(String id) {
            if (failure != null) throw failure;
            stored.remove(id);
        }
    }, new RedisAccess(metrics, clock::get));

    private TrackedSession<MapSession> existing() {
        var session = sessions.createSession();
        sessions.save(session);
        return sessions.findById(session.getId());
    }
    private void redisFails() { failure = new QueryTimeoutException("test"); clock.addAndGet(Duration.ofSeconds(2).toNanos()); }

    @Test void onlyTheTimeOfLastUseMayBeLost() {
        var session = existing();
        session.setLastAccessedTime(Instant.now());
        redisFails();
        assertThatCode(() -> sessions.save(session)).doesNotThrowAnyException();
        assertThat(metrics.counter("kaipay.shared.state.failures").count()).isEqualTo(1);
        failure = new IllegalStateException("Session was invalidated");
        clock.addAndGet(Duration.ofSeconds(2).toNanos());
        assertThatCode(() -> sessions.save(session)).as("signed out meanwhile").doesNotThrowAnyException();
    }
    @Test void everyLostChangeIsReported() {
        List<Consumer<TrackedSession<MapSession>>> changes = List.of(session -> session.setAttribute("a", 1),
                session -> session.removeAttribute("a"), TrackedSession::changeSessionId,
                session -> session.setMaxInactiveInterval(Duration.ofMinutes(1)));
        for (var change : changes) {
            failure = null;
            clock.addAndGet(Duration.ofSeconds(2).toNanos());
            var session = existing();
            change.accept(session);
            redisFails();
            assertThatThrownBy(() -> sessions.save(session)).isInstanceOf(SharedStateUnavailableException.class);
            failure = new IllegalStateException("Session was invalidated");
            clock.addAndGet(Duration.ofSeconds(2).toNanos());
            assertThatThrownBy(() -> sessions.save(session)).isInstanceOf(SharedStateUnavailableException.class);
        }
        failure = null;
        clock.addAndGet(Duration.ofSeconds(2).toNanos());
        var created = sessions.createSession();
        redisFails();
        assertThatThrownBy(() -> sessions.save(created)).isInstanceOf(SharedStateUnavailableException.class);
    }
    @Test void aStoredChangeIsNotReportedAgainWhenALaterSaveFails() {
        var session = existing();
        session.setAttribute("a", 1);
        sessions.save(session);
        redisFails();
        assertThatCode(() -> sessions.save(session)).doesNotThrowAnyException();
    }
    @Test void readingAndDeletingReportAnOutage() {
        redisFails();
        assertThatThrownBy(() -> sessions.findById("a")).isInstanceOf(SharedStateUnavailableException.class);
        clock.addAndGet(Duration.ofSeconds(2).toNanos());
        assertThatThrownBy(() -> sessions.deleteById("a")).isInstanceOf(SharedStateUnavailableException.class);
    }
    @Test void anUnknownSessionIsAbsentAndDeletingItAgainIsFine() {
        assertThat(sessions.findById("a")).isNull();
        assertThatCode(() -> sessions.deleteById("a")).doesNotThrowAnyException();
    }
}
