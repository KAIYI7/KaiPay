package com.lky.experimental.bridge;

import static com.lky.experimental.bridge.Model.*;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Watch mode: counts the genuine notification candidates of one amount, without ever saying who paid.
 * Single-process serialized decisions, persisted before visible success, as in {@link ObservationService}.
 *
 * <p>A watch has no payer, no match to a person and no confirmation. An observation is {@code MATCHED} while it
 * counts, and {@code INVALIDATED} once its notification changed. Its {@code requestId} is the watch's ID.
 */
final class AmountWatchService {
    static final int MAX_WATCHES = 100;
    /** Fixed: the companion also keeps an undelivered notification for at most a day. */
    static final long WINDOW_SECONDS = 86_400;
    private static final int CLOCK_SKEW_SECONDS = 30;
    private final SnapshotStore store;
    private final Clock clock;
    private final UUID deviceId;
    private WatchSnapshot state;

    AmountWatchService(SnapshotStore store, Clock clock, UUID deviceId) {
        this.store = store; this.clock = clock; this.deviceId = Objects.requireNonNull(deviceId);
        WatchSnapshot loaded = store.load(WatchSnapshot.class, new WatchSnapshot(List.of(), List.of()));
        try { validateStored(loaded); }
        catch (Exception ignored) { throw new IllegalStateException("Invalid experimental store"); }
        state = new WatchSnapshot(List.copyOf(loaded.watches()), List.copyOf(loaded.observations()));
    }

    private static void validateStored(WatchSnapshot stored) {
        if (stored.watches().size() > MAX_WATCHES || stored.observations().size() > ObservationService.MAX_OBSERVATIONS)
            throw new IllegalArgumentException();
        HashSet<UUID> ids = new HashSet<>(), references = new HashSet<>(), events = new HashSet<>();
        for (AmountWatch w : stored.watches()) {
            ObservationService.amount(w.amountMinor());
            if (!ids.add(Objects.requireNonNull(w.id())) || !references.add(Objects.requireNonNull(w.reference()))
                    || !w.expiresAt().equals(w.createdAt().plusSeconds(WINDOW_SECONDS))) throw new IllegalArgumentException();
        }
        HashSet<UUID> counted = new HashSet<>();
        for (Observation o : stored.observations()) {
            Candidate event = o.candidate();
            ObservationService.validate(event, true);
            AmountWatch watch = stored.watches().stream().filter(w -> w.id().equals(o.requestId())).findFirst().orElseThrow();
            boolean known = o.disposition() == Disposition.MATCHED || o.disposition() == Disposition.INVALIDATED
                    || o.disposition() == Disposition.UPDATE_IGNORED;
            if (!events.add(event.eventId()) || o.acceptedAt() == null || !known || event.source() != Source.TNG_NOTIFICATION_CANDIDATE)
                throw new IllegalArgumentException();
            // One notification counts at most once, only at its watch's amount and inside its window.
            if (o.disposition() == Disposition.MATCHED && (!counted.add(event.notificationId())
                    || watch.amountMinor() != event.amountMinor() || !inside(watch, event.observedAt()) || !inside(watch, o.acceptedAt())))
                throw new IllegalArgumentException();
        }
    }

    record WatchPut(WatchView watch, boolean created) {}

    /** Idempotent create-by-reference: the lookup comes first, so a replay is never blocked by its own hold. */
    synchronized WatchPut put(UUID reference, Integer amountMinor) {
        Objects.requireNonNull(reference);
        ObservationService.amount(amountMinor);
        Instant now = clock.instant();
        AmountWatch bound = find(reference);
        if (bound != null) {
            if (bound.amountMinor() != amountMinor) throw new BridgeFailure(409, "REFERENCE_CONFLICT");
            return new WatchPut(view(bound, now), false);
        }
        if (state.watches().size() >= MAX_WATCHES) throw new BridgeFailure(409, "REQUEST_CAPACITY");
        // Two open watches on one amount would both count the same payment.
        if (state.watches().stream().anyMatch(w -> w.amountMinor() == amountMinor && now.isBefore(w.expiresAt())))
            throw new BridgeFailure(409, "SAME_AMOUNT_HELD");
        AmountWatch watch = new AmountWatch(UUID.randomUUID(), reference, amountMinor, now, now.plusSeconds(WINDOW_SECONDS));
        List<AmountWatch> watches = new ArrayList<>(state.watches()); watches.add(watch);
        publish(new WatchSnapshot(watches, state.observations()));
        return new WatchPut(view(watch, now), true);
    }

    synchronized WatchView get(UUID reference) {
        AmountWatch watch = find(reference);
        if (watch == null) throw new BridgeFailure(404, "REFERENCE_NOT_FOUND");
        return view(watch, clock.instant());
    }

    /** Stores a candidate only when an open watch wants its amount. Late delivery counts: the phone's time decides. */
    synchronized Observation ingest(Candidate event) {
        ObservationService.validate(event, true);
        if (!deviceId.equals(event.deviceId())) throw new BridgeFailure(422, "DEVICE_SCOPE_INVALID");
        if (event.source() != Source.TNG_NOTIFICATION_CANDIDATE) throw new BridgeFailure(422, "SYNTHETIC_DISABLED");
        Observation existing = observation(event.eventId());
        if (existing != null) {
            if (!existing.candidate().equals(event)) throw new BridgeFailure(409, "EVENT_ID_REUSED");
            return existing;
        }
        Instant now = clock.instant();
        if (event.observedAt().isAfter(now.plusSeconds(CLOCK_SKEW_SECONDS))) throw new BridgeFailure(422, "EVENT_TIME_INVALID");
        Observation first = state.observations().stream()
                .filter(o -> o.candidate().notificationId().equals(event.notificationId())).findFirst().orElse(null);
        if (first != null) {
            // The same notification again, whatever it says now: a correction or a second payment. Never a second count.
            List<Observation> changed = withdrawn(event.notificationId());
            Observation update = new Observation(event, Disposition.UPDATE_IGNORED, first.requestId(), now);
            if (hasCapacity()) changed.add(update);
            publish(new WatchSnapshot(state.watches(), changed));
            if (!changed.contains(update)) throw new BridgeFailure(409, "OBSERVATION_CAPACITY");
            return update;
        }
        AmountWatch watch = state.watches().stream().filter(w -> w.amountMinor() == event.amountMinor()
                && inside(w, now) && inside(w, event.observedAt())).findFirst().orElseThrow(() -> new BridgeFailure(422, "GENUINE_DISABLED"));
        if (!hasCapacity()) throw new BridgeFailure(409, "OBSERVATION_CAPACITY");
        Observation counted = new Observation(event, Disposition.MATCHED, watch.id(), now);
        List<Observation> observations = new ArrayList<>(state.observations()); observations.add(counted);
        publish(new WatchSnapshot(state.watches(), observations));
        return counted;
    }

    /** The companion saw the notification change. Also accepted after the watch ended, because the count was wrong. */
    synchronized Observation invalidate(UUID eventId, Invalidation input) {
        if (input == null || !"NOTIFICATION_CHANGED".equals(input.reason())) throw new BridgeFailure(422, "INVALIDATION_INVALID");
        Observation original = observation(eventId);
        if (original == null) throw new BridgeFailure(404, "OBSERVATION_NOT_FOUND");
        if (original.disposition() == Disposition.INVALIDATED) return original;
        List<Observation> changed = withdrawn(original.candidate().notificationId());
        changed.replaceAll(o -> o.candidate().eventId().equals(eventId) ? o.withDisposition(Disposition.INVALIDATED) : o);
        publish(new WatchSnapshot(state.watches(), changed));
        return observation(eventId);
    }

    private List<Observation> withdrawn(UUID notificationId) {
        List<Observation> changed = new ArrayList<>(state.observations());
        changed.replaceAll(o -> o.candidate().notificationId().equals(notificationId) && o.disposition() == Disposition.MATCHED
                ? o.withDisposition(Disposition.INVALIDATED) : o);
        return changed;
    }
    private WatchView view(AmountWatch watch, Instant now) {
        List<Observation> mine = state.observations().stream().filter(o -> watch.id().equals(o.requestId())).toList();
        long seen = mine.stream().filter(o -> o.disposition() == Disposition.MATCHED).count();
        long unclear = mine.stream().filter(o -> o.disposition() == Disposition.INVALIDATED).map(o -> o.candidate().notificationId()).distinct().count();
        return new WatchView(watch.reference(), watch.id(), watch.amountMinor(), now.isBefore(watch.expiresAt()) ? WatchStatus.WATCHING : WatchStatus.ENDED,
                (int) seen, (int) unclear, watch.createdAt(), watch.expiresAt(), EvidenceMode.OBSERVED_NOTIFICATION);
    }
    private static boolean inside(AmountWatch watch, Instant at) { return !at.isBefore(watch.createdAt()) && at.isBefore(watch.expiresAt()); }
    private boolean hasCapacity() { return state.observations().size() < ObservationService.MAX_OBSERVATIONS && store.hasEvidenceHeadroom(state); }
    private AmountWatch find(UUID reference) { return state.watches().stream().filter(w -> w.reference().equals(reference)).findFirst().orElse(null); }
    private Observation observation(UUID id) { return state.observations().stream().filter(o -> o.candidate().eventId().equals(id)).findFirst().orElse(null); }
    private void publish(WatchSnapshot next) {
        WatchSnapshot immutable = new WatchSnapshot(List.copyOf(next.watches()), List.copyOf(next.observations())); store.save(immutable); state = immutable;
    }
}
