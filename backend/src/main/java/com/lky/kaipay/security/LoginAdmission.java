package com.lky.kaipay.security;

import com.lky.kaipay.sharedstate.SharedLimits;
import com.lky.kaipay.sharedstate.SharedStateUnavailableException;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Admission that is never keyed by an account or an unverified forwarded header. Every attempt is counted in this JVM
 * first, which also limits how many run at once, and then together with the other instances if there are any.
 */
public final class LoginAdmission {
    private final int peerLimit, totalLimit, concurrentLimit, peerCapacity;
    private final long windowNanos;
    private final LongSupplier ticker;
    private final Duration window;
    private final SharedLimits shared;
    private final String name;
    private final boolean refuseWithoutShared;
    private final Map<String, Window> peers = new HashMap<>();
    private Window total;
    private int inFlight;

    public LoginAdmission(int peerLimit, int totalLimit, int concurrentLimit, int peerCapacity, Duration window) {
        this(peerLimit, totalLimit, concurrentLimit, peerCapacity, window, System::nanoTime);
    }

    /** @param refuseWithoutShared whether an attempt fails when the shared count is unknown, or this JVM's count decides */
    public LoginAdmission(int peerLimit, int totalLimit, int concurrentLimit, int peerCapacity, Duration window,
                          SharedLimits shared, String name, boolean refuseWithoutShared) {
        this(peerLimit, totalLimit, concurrentLimit, peerCapacity, window, System::nanoTime, shared, name, refuseWithoutShared);
    }

    LoginAdmission(int peerLimit, int totalLimit, int concurrentLimit, int peerCapacity,
                   Duration window, LongSupplier ticker) {
        this(peerLimit, totalLimit, concurrentLimit, peerCapacity, window, ticker, SharedLimits.NONE, "", false);
    }

    LoginAdmission(int peerLimit, int totalLimit, int concurrentLimit, int peerCapacity, Duration window,
                   LongSupplier ticker, SharedLimits shared, String name, boolean refuseWithoutShared) {
        if (peerLimit < 1 || peerLimit > 10000 || totalLimit < peerLimit || totalLimit > 100000
                || concurrentLimit < 1 || concurrentLimit > 32 || peerCapacity < 1 || peerCapacity > 65536
                || window.compareTo(Duration.ofSeconds(1)) < 0 || window.compareTo(Duration.ofHours(1)) > 0) {
            throw new IllegalArgumentException("Invalid login admission bounds");
        }
        this.peerLimit = peerLimit; this.totalLimit = totalLimit;
        this.concurrentLimit = concurrentLimit; this.peerCapacity = peerCapacity;
        this.windowNanos = window.toNanos(); this.ticker = ticker; this.window = window;
        this.shared = shared; this.name = name; this.refuseWithoutShared = refuseWithoutShared;
    }

    /** @throws SharedStateUnavailableException if the shared count is unknown and must be known */
    public Decision acquire(String remoteAddress) {
        Decision here = acquireHere(remoteAddress);
        if (here.permit() == null) return here;
        Duration wait = Duration.ZERO;
        boolean admitted = false;
        try {
            wait = shared.take(window, List.of(new SharedLimits.Budget(name + ":total", totalLimit),
                    new SharedLimits.Budget(name + ":peer:" + remoteAddress, peerLimit)));
            admitted = wait.isZero();
            return admitted ? here : new Decision(null, seconds(wait.toNanos()));
        } catch (SharedStateUnavailableException unknown) {
            admitted = !refuseWithoutShared;
            if (admitted) return here;
            throw unknown;
        } finally {
            if (!admitted) here.permit().cancel(wait);
        }
    }

    private synchronized Decision acquireHere(String remoteAddress) {
        long now = ticker.getAsLong();
        peers.values().removeIf(window -> !refused(window, now) && (window.attempts == 0 || expired(window, now)));
        if (total == null || expired(total, now)) total = new Window(now);
        // A servlet peer address is bounded. Invalid peers fail closed without retaining input.
        if (remoteAddress == null || remoteAddress.isBlank() || remoteAddress.length() > 64)
            return new Decision(null, 1);
        Window peer = peers.get(remoteAddress);
        if (total.attempts >= totalLimit) return new Decision(null, remaining(total, now));
        if (peer != null && refused(peer, now)) return new Decision(null, seconds(peer.refusedUntil - now));
        if (peer != null && peer.attempts >= peerLimit) return new Decision(null, remaining(peer, now));
        if (inFlight >= concurrentLimit) return new Decision(null, 1);
        if (peer == null && peers.size() >= peerCapacity) {
            // Do not evict active budgets: rotating addresses must not reset them.
            long earliest = peers.values().stream().mapToLong(window -> remaining(window, now)).min().orElse(1);
            return new Decision(null, earliest);
        }
        if (peer == null) { peer = new Window(now); peers.put(remoteAddress, peer); }
        peer.attempts++;
        total.attempts++;
        inFlight++;
        return new Decision(new Permit(this, remoteAddress, peer, total), 0);
    }

    private boolean expired(Window window, long now) { return now - window.started >= windowNanos; }
    private static boolean refused(Window window, long now) { return window.refusedUntil - now > 0; }
    private long remaining(Window window, long now) { return seconds(windowNanos - (now - window.started)); }
    private static long seconds(long nanos) { return Math.max(1, (nanos + 999999999L) / 1000000000L); }
    private synchronized void release(Permit permit) {
        if (!permit.released) { permit.released = true; inFlight--; }
    }
    /** A refused attempt counts nowhere. The refusal is remembered, so that repeating it takes neither a slot nor a call to Redis. */
    private synchronized void cancel(Permit permit, Duration wait) {
        release(permit);
        permit.total.attempts--;
        permit.peer.attempts--;
        long now = ticker.getAsLong();
        if (!wait.isZero()) permit.peer.refusedUntil = now + wait.toNanos();
        if (permit.peer.attempts == 0 && !refused(permit.peer, now)) peers.remove(permit.address, permit.peer);
    }
    // Package-private observability for deterministic resource-bound regressions, no operator reset API.
    synchronized int peerCount() { return peers.size(); }
    private static final class Window {
        private final long started;
        private long refusedUntil;
        private int attempts;
        private Window(long started) { this.started = started; this.refusedUntil = started; }
    }
    public record Decision(Permit permit, long retryAfterSeconds) {}
    public static final class Permit implements AutoCloseable {
        private final LoginAdmission owner;
        private final String address;
        private final Window peer, total;
        private boolean released;
        private Permit(LoginAdmission owner, String address, Window peer, Window total) {
            this.owner = owner; this.address = address; this.peer = peer; this.total = total;
        }
        @Override public void close() { owner.release(this); }
        /** Ends the attempt and takes it out of this JVM's count. The shared count keeps it until its window ends. */
        void giveBack() { cancel(Duration.ZERO); }
        private void cancel(Duration wait) { owner.cancel(this, wait); }
    }
}
