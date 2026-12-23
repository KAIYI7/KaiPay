package com.lky.kaipay.sharedstate;

import org.springframework.session.Session;
import org.springframework.session.SessionRepository;

/**
 * Decides what a failed save means. A lost change must reach the browser: it may not hold a cookie for a session that was
 * not stored. A lost "last used" time may not, because the answer it would replace can be that of a committed payment.
 */
final class SharedSessions<S extends Session> implements SessionRepository<TrackedSession<S>> {
    private final SessionRepository<S> sessions;
    private final RedisAccess redis;

    SharedSessions(SessionRepository<S> sessions, RedisAccess redis) { this.sessions = sessions; this.redis = redis; }

    @Override public TrackedSession<S> createSession() { return new TrackedSession<>(sessions.createSession(), true); }

    @Override public void save(TrackedSession<S> tracked) {
        try {
            redis.call(() -> { sessions.save(tracked.session); return null; });
            tracked.changed = false;
        } catch (SharedStateUnavailableException outage) {
            if (tracked.changed) throw outage;
        } catch (IllegalStateException deleted) {
            // Signed out, or given a new ID by another sign-in, while this request ran. Nothing is stored again.
            if (tracked.changed) throw new SharedStateUnavailableException("The session was deleted meanwhile", deleted);
        }
    }

    @Override public TrackedSession<S> findById(String id) {
        S session = redis.call(() -> sessions.findById(id));
        return session == null ? null : new TrackedSession<>(session, false);
    }

    @Override public void deleteById(String id) { redis.call(() -> { sessions.deleteById(id); return null; }); }
}
