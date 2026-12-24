package com.lky.kaipay.security;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * The sandboxes that visitors of the public demo use right now, and the limits on them. A sandbox is an ordinary merchant
 * with one ordinary user, so this class decides how many there are, how long each lasts and how much it may do, never who
 * may see what. It lives in this process, as the sessions do: a restart ends both.
 *
 * <p>There is no fixed number for a day, because one person could use it up and close the demo for everybody. Places
 * become free again when sandboxes end.
 */
final class DemoSandboxes {

    /**
     * @param active          sandboxes in use at the same time
     * @param activePerVisitor the same for one visitor
     * @param startsPerHour   sandboxes one visitor may start in an hour
     * @param startsPerHourInTotal the same for all visitors together; it bounds how fast the database can grow
     * @param actions         payments, captures and refunds in one sandbox, refused and repeated ones included
     * @param idle            a sandbox ends after this time without a request
     * @param lifetime        a sandbox ends after this time in any case, or one visitor could collect all places
     */
    record Limits(int active, int activePerVisitor, int startsPerHour, int startsPerHourInTotal, int actions,
                  Duration idle, Duration lifetime) {
        Limits {
            if (activePerVisitor < 1 || active < activePerVisitor || active > 1000 || startsPerHour < 1
                    || startsPerHourInTotal < Math.max(active, startsPerHour) || startsPerHourInTotal > 10000 || actions < 1
                    || !idle.isPositive() || idle.compareTo(lifetime) > 0 || lifetime.compareTo(Duration.ofHours(24)) > 0) {
                throw new IllegalArgumentException("Invalid demo limits");
            }
        }
    }

    enum Refusal {
        /** Too many visitors at the moment. */
        FULL,
        /** This visitor has too many sandboxes, or started too many. */
        VISITOR
    }

    /** Either the ID for the user of the new sandbox, or why there is none and when trying again may help. */
    record Place(UUID user, Refusal refusal, long retryAfterSeconds) {}

    /** The same session has just started a sandbox, for example by a double click. */
    static final Place REPEATED = new Place(null, null, 0);

    enum Use { ALLOWED, ACTIONS_USED_UP, ENDED }

    private static final long HOUR = Duration.ofHours(1).toNanos();

    private final Limits limits;
    private final long idle, lifetime;
    private final LongSupplier ticker;
    private final Map<UUID, Sandbox> sandboxes = new HashMap<>();
    private final List<Start> starts = new ArrayList<>();

    DemoSandboxes(Limits limits) { this(limits, System::nanoTime); }

    DemoSandboxes(Limits limits, LongSupplier ticker) {
        this.limits = limits;
        this.idle = limits.idle().toNanos();
        this.lifetime = limits.lifetime().toNanos();
        this.ticker = ticker;
    }

    /**
     * Takes a place. The caller creates the merchant and user afterwards, and calls {@link #cancel} if that fails.
     *
     * @param visitor  what counts as one visitor, or null if the proxy didn't name one, which is refused
     * @param session  the session that asks. It ends with a successful start, so it can't start a second sandbox.
     * @param replaced the user of the sandbox this one replaces, or null. It doesn't count here, and keeps its place until
     *                 the caller ends it: a refused visitor stays in the sandbox they have.
     */
    synchronized Place start(String visitor, String session, UUID replaced) {
        if (visitor == null) return new Place(null, Refusal.VISITOR, 60);
        long now = ticker.getAsLong();
        sandboxes.values().removeIf(sandbox -> remaining(sandbox, now) <= 0);
        starts.removeIf(start -> now - start.at >= HOUR);

        if (starts.stream().anyMatch(start -> start.session.equals(session))) return REPEATED;

        List<Sandbox> others = sandboxes.entrySet().stream().filter(entry -> !entry.getKey().equals(replaced))
                .map(Map.Entry::getValue).toList();
        // How long each limit lasts, or 0 if it allows a start. Trying again helps only after the longest one.
        long forVisitor = Math.max(
                wait(others.stream().filter(sandbox -> sandbox.start.visitor.equals(visitor)).map(sandbox -> remaining(sandbox, now)), limits.activePerVisitor()),
                wait(starts.stream().filter(start -> start.visitor.equals(visitor)).map(start -> HOUR - (now - start.at)), limits.startsPerHour()));
        long forAll = Math.max(
                wait(others.stream().map(sandbox -> remaining(sandbox, now)), limits.active()),
                wait(starts.stream().map(start -> HOUR - (now - start.at)), limits.startsPerHourInTotal()));
        if (forVisitor > 0 || forAll > 0) {
            return new Place(null, forVisitor > 0 ? Refusal.VISITOR : Refusal.FULL, Math.ceilDiv(Math.max(forVisitor, forAll), 1_000_000_000L));
        }

        UUID user = UUID.randomUUID();
        Start start = new Start(visitor, session, now);
        starts.add(start);
        sandboxes.put(user, new Sandbox(start, now));
        return new Place(user, null, 0);
    }

    /** The sandbox could not be created: its place is free again, and the attempt doesn't count. */
    synchronized void cancel(UUID user) {
        Sandbox sandbox = sandboxes.remove(user);
        if (sandbox != null) starts.remove(sandbox.start);
    }

    /** Every request of a signed-in visitor. An action is a request that creates or moves simulated money. */
    synchronized Use use(UUID user, boolean action) {
        long now = ticker.getAsLong();
        Sandbox sandbox = sandboxes.get(user);
        if (sandbox == null) return Use.ENDED;
        if (remaining(sandbox, now) <= 0) {
            sandboxes.remove(user);
            return Use.ENDED;
        }
        sandbox.lastUsed = now;
        if (!action) return Use.ALLOWED;
        if (sandbox.actions >= limits.actions()) return Use.ACTIONS_USED_UP;
        sandbox.actions++;
        return Use.ALLOWED;
    }

    /** The visitor left. The place is free at once; the hourly count stays. */
    synchronized void end(UUID user) { sandboxes.remove(user); }

    synchronized int active() { return sandboxes.size(); }

    private long remaining(Sandbox sandbox, long now) {
        return Math.min(idle - (now - sandbox.lastUsed), lifetime - (now - sandbox.start.at));
    }

    /** The time until fewer than the limit are left, from how long each one still counts. */
    private static long wait(Stream<Long> left, int limit) {
        List<Long> sorted = left.sorted().toList();
        return sorted.size() < limit ? 0 : sorted.get(sorted.size() - limit);
    }

    /** A class, not a record: two starts of one visitor at the same moment are two starts. */
    private static final class Start {
        private final String visitor, session;
        private final long at;
        private Start(String visitor, String session, long at) { this.visitor = visitor; this.session = session; this.at = at; }
    }

    private static final class Sandbox {
        private final Start start;
        private long lastUsed;
        private int actions;
        private Sandbox(Start start, long now) { this.start = start; this.lastUsed = now; }
    }
}
