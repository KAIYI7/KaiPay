package com.lky.kaipay.sharedstate;

import org.springframework.session.Session;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;

/** Remembers whether a session has more to store than the time of its last use. Spring Session keeps that to itself. */
final class TrackedSession<S extends Session> implements Session {
    final S session;
    boolean changed;

    TrackedSession(S session, boolean changed) { this.session = session; this.changed = changed; }

    @Override public String changeSessionId() { changed = true; return session.changeSessionId(); }
    @Override public void setAttribute(String name, Object value) { changed = true; session.setAttribute(name, value); }
    @Override public void removeAttribute(String name) { changed = true; session.removeAttribute(name); }
    @Override public void setMaxInactiveInterval(Duration interval) { changed = true; session.setMaxInactiveInterval(interval); }

    @Override public void setLastAccessedTime(Instant time) { session.setLastAccessedTime(time); }
    @Override public String getId() { return session.getId(); }
    @Override public <T> T getAttribute(String name) { return session.getAttribute(name); }
    @Override public Set<String> getAttributeNames() { return session.getAttributeNames(); }
    @Override public Instant getCreationTime() { return session.getCreationTime(); }
    @Override public Instant getLastAccessedTime() { return session.getLastAccessedTime(); }
    @Override public Duration getMaxInactiveInterval() { return session.getMaxInactiveInterval(); }
    @Override public boolean isExpired() { return session.isExpired(); }
}
