package com.lky.experimental.bridge;

import static com.lky.experimental.bridge.Model.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Watch mode: what counts, what does not, and what the store accepts. Real files, a settable clock. */
class AmountWatchServiceTest {
    static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    static final UUID DEVICE = NotificationCandidateTest.DEVICE_ID;
    @TempDir Path directory;
    Path file;
    ObjectMapper mapper;
    CheckoutHttpTest.MutableClock clock;
    SnapshotStore store;
    AmountWatchService service;

    static ObjectMapper strictMapper() {
        var builder = org.springframework.http.converter.json.Jackson2ObjectMapperBuilder.json();
        new BridgeConfiguration().strictJson().customize(builder);
        return builder.featuresToEnable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .featuresToDisable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
    }
    @BeforeEach void setup() {
        file = directory.resolve("state.json");
        mapper = strictMapper();
        clock = new CheckoutHttpTest.MutableClock(START);
        open();
    }
    void open() { store = new SnapshotStore(file, mapper); service = new AmountWatchService(store, clock, DEVICE); }
    void restart() throws Exception { store.close(); open(); }
    @AfterEach void close() throws Exception { store.close(); }

    static Candidate event(UUID id, UUID notification, int sequence, Instant at, int amount) {
        return new Candidate(id, notification, sequence, at, amount, Source.TNG_NOTIFICATION_CANDIDATE, DEVICE, "INCOMING_CANDIDATE",
                "tng.receipt.kaching.en.observed.v1", "RULE_MATCHED");
    }
    Candidate payment(int amount) { return event(UUID.randomUUID(), UUID.randomUUID(), 1, clock.now, amount); }
    UUID watch(int amount) { UUID reference = UUID.randomUUID(); assertThat(service.put(reference, amount).created()).isTrue(); return reference; }
    void counts(UUID reference, int seen, int unclear) {
        assertThat(service.get(reference)).extracting(WatchView::seen, WatchView::unclear).containsExactly(seen, unclear);
    }
    void refused(int status, String code, org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(BridgeFailure.class, failure ->
                assertThat(failure).extracting(f -> f.status, f -> f.code).containsExactly(status, code));
    }
    static final Invalidation CHANGED = new Invalidation("NOTIFICATION_CHANGED");

    @Test void threeEqualPaymentsCountAsThreeAndOnlyOnTheirOwnAmount() throws Exception {
        UUID twenty = watch(2000), other = watch(2350);
        for (int i = 1; i <= 3; i++) {
            Observation stored = service.ingest(payment(2000));
            assertThat(stored.disposition()).isEqualTo(Disposition.MATCHED);
            counts(twenty, i, 0);
        }
        counts(other, 0, 0);
        restart();
        counts(twenty, 3, 0);
        assertThat(service.get(twenty)).extracting(WatchView::status, WatchView::createdAt, WatchView::expiresAt, WatchView::evidenceMode)
                .containsExactly(WatchStatus.WATCHING, START, START.plusSeconds(86_400), EvidenceMode.OBSERVED_NOTIFICATION);
    }

    @Test void creationIsIdempotentAndAnOpenWatchHoldsItsAmount() throws Exception {
        UUID reference = watch(2000);
        service.ingest(payment(2000));
        byte[] before = Files.readAllBytes(file);
        var replay = service.put(reference, 2000);
        assertThat(replay.created()).isFalse();
        assertThat(replay.watch().seen()).isEqualTo(1);
        refused(409, "REFERENCE_CONFLICT", () -> service.put(reference, 1999));
        refused(409, "SAME_AMOUNT_HELD", () -> service.put(UUID.randomUUID(), 2000));
        for (Integer invalid : new Integer[]{null, 0, -1, 1_000_001}) refused(422, "AMOUNT_INVALID", () -> service.put(UUID.randomUUID(), invalid));
        refused(404, "REFERENCE_NOT_FOUND", () -> service.get(UUID.randomUUID()));
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
        // The end frees the amount; the old watch stays readable and its replay does not reopen it.
        clock.now = START.plusSeconds(86_400);
        watch(2000);
        assertThat(service.put(reference, 2000).watch()).extracting(WatchView::status, WatchView::seen).containsExactly(WatchStatus.ENDED, 1);
    }

    @Test void theNumberOfWatchesIsBounded() {
        for (int i = 1; i <= AmountWatchService.MAX_WATCHES; i++) watch(i);
        refused(409, "REQUEST_CAPACITY", () -> service.put(UUID.randomUUID(), 5000));
    }

    @Test void onlyPaymentsSeenDuringTheWatchCountWhateverTheirDelay() throws Exception {
        UUID reference = watch(2000);
        clock.now = START.plusSeconds(50_000);
        service.ingest(event(UUID.randomUUID(), UUID.randomUUID(), 1, START, 2000)); // the first moment, delivered hours later
        counts(reference, 1, 0);
        byte[] before = Files.readAllBytes(file);
        refused(422, "GENUINE_DISABLED", () -> service.ingest(event(UUID.randomUUID(), UUID.randomUUID(), 1, START.minusMillis(1), 2000)));
        refused(422, "GENUINE_DISABLED", () -> service.ingest(payment(1999)));
        refused(422, "EVENT_TIME_INVALID", () -> service.ingest(event(UUID.randomUUID(), UUID.randomUUID(), 1, clock.now.plusSeconds(31), 2000)));
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
        clock.now = START.plusSeconds(86_400).minusMillis(1);
        service.ingest(payment(2000));
        refused(422, "GENUINE_DISABLED", () -> service.ingest(event(UUID.randomUUID(), UUID.randomUUID(), 1, START.plusSeconds(86_400), 2000)));
        clock.now = START.plusSeconds(86_400);
        refused(422, "GENUINE_DISABLED", () -> service.ingest(event(UUID.randomUUID(), UUID.randomUUID(), 1, START.plusSeconds(86_399), 2000)));
        counts(reference, 2, 0);
    }

    @Test void aRetryCountsOnceAndAReusedEventIdIsRefused() {
        UUID reference = watch(2000);
        Candidate first = payment(2000);
        Observation stored = service.ingest(first);
        assertThat(service.ingest(first)).isEqualTo(stored);
        refused(409, "EVENT_ID_REUSED", () -> service.ingest(event(first.eventId(), UUID.randomUUID(), 1, clock.now, 2000)));
        counts(reference, 1, 0);
        // A lost acknowledgement is answered the same way after the watch ended.
        clock.now = START.plusSeconds(90_000);
        assertThat(service.ingest(first)).isEqualTo(stored);
    }

    @Test void aChangedNotificationLeavesTheCountAndIsUnclearOnce() throws Exception {
        UUID reference = watch(2000);
        Candidate kept = payment(2000), changed = payment(2000);
        service.ingest(kept); service.ingest(changed);
        assertThat(service.invalidate(changed.eventId(), CHANGED).disposition()).isEqualTo(Disposition.INVALIDATED);
        counts(reference, 1, 1);
        assertThat(service.invalidate(changed.eventId(), CHANGED).disposition()).isEqualTo(Disposition.INVALIDATED);
        // A further event of that notification neither counts nor adds a second unclear one, at any amount.
        Candidate update = event(UUID.randomUUID(), changed.notificationId(), 2, clock.now, 1500);
        assertThat(service.ingest(update).disposition()).isEqualTo(Disposition.UPDATE_IGNORED);
        assertThat(service.invalidate(update.eventId(), CHANGED).disposition()).isEqualTo(Disposition.INVALIDATED);
        counts(reference, 1, 1);
        // An update alone does the same as an invalidation.
        service.ingest(event(UUID.randomUUID(), kept.notificationId(), 2, clock.now, 2000));
        counts(reference, 0, 2);
        restart();
        counts(reference, 0, 2);
        refused(404, "OBSERVATION_NOT_FOUND", () -> service.invalidate(UUID.randomUUID(), CHANGED));
        refused(422, "INVALIDATION_INVALID", () -> service.invalidate(kept.eventId(), new Invalidation("OTHER")));
    }

    @Test void aChangeIsStillAppliedAfterTheWatchEnded() {
        UUID reference = watch(2000);
        Candidate only = payment(2000);
        service.ingest(only);
        clock.now = START.plusSeconds(86_401);
        service.invalidate(only.eventId(), CHANGED);
        counts(reference, 0, 1);
    }

    @Test void onlyGenuineCandidatesOfTheAssignedPhoneAreAccepted() {
        watch(2000);
        Candidate good = payment(2000);
        refused(422, "SYNTHETIC_DISABLED", () -> service.ingest(new Candidate(good.eventId(), good.notificationId(), 1, clock.now, 2000,
                Source.SYNTHETIC, DEVICE, "INCOMING_CANDIDATE", "synthetic.debug.v1", "SYNTHETIC")));
        refused(422, "DEVICE_SCOPE_INVALID", () -> service.ingest(new Candidate(good.eventId(), good.notificationId(), 1, clock.now, 2000,
                Source.TNG_NOTIFICATION_CANDIDATE, UUID.randomUUID(), "INCOMING_CANDIDATE", "tng.receipt.en.observed.v1", "RULE_MATCHED")));
        refused(422, "PROFILE_UNSUPPORTED", () -> service.ingest(new Candidate(good.eventId(), good.notificationId(), 1, clock.now, 2000,
                Source.TNG_NOTIFICATION_CANDIDATE, DEVICE, "INCOMING_CANDIDATE", "unknown", "RULE_MATCHED")));
    }

    @Test void competingCreationsHoldTheAmountOnceAndCompetingPaymentsAllCount() throws Exception {
        List<Callable<String>> creations = new ArrayList<>();
        CyclicBarrier together = new CyclicBarrier(8);
        for (int i = 0; i < 8; i++) creations.add(() -> {
            together.await();
            try { service.put(UUID.randomUUID(), 2000); return "created"; } catch (BridgeFailure refused) { return refused.code; }
        });
        List<Callable<Disposition>> payments = new ArrayList<>();
        for (int i = 0; i < 8; i++) { Candidate p = payment(2000); payments.add(() -> { together.await(); return service.ingest(p).disposition(); }); }
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<String> results = new ArrayList<>();
            for (var f : pool.invokeAll(creations)) results.add(f.get());
            assertThat(results).containsOnlyOnce("created").hasSize(8).filteredOn("SAME_AMOUNT_HELD"::equals).hasSize(7);
            for (var f : pool.invokeAll(payments)) assertThat(f.get()).isEqualTo(Disposition.MATCHED);
        }
        WatchSnapshot stored = mapper.readValue(file.toFile(), WatchSnapshot.class);
        assertThat(service.get(stored.watches().getFirst().reference()).seen()).isEqualTo(8);
    }

    @Test void aFailedWriteChangesNothing() throws Exception {
        UUID reference = watch(2000);
        Files.createDirectory(directory.resolve("state.json.tmp")); // the next write cannot open its temporary file
        Files.createFile(directory.resolve("state.json.tmp").resolve("keep"));
        refused(503, "STORE_UNAVAILABLE", () -> service.ingest(payment(2000)));
        refused(503, "STORE_UNAVAILABLE", () -> service.put(UUID.randomUUID(), 1000));
        counts(reference, 0, 0);
    }

    @Test void storesOfOtherModesAndDamagedStoresAreRefusedBothWays() throws Exception {
        watch(2000);
        service.ingest(payment(2000));
        String good = Files.readString(file);
        store.close();
        try (SnapshotStore other = new SnapshotStore(file, mapper)) {
            assertThatThrownBy(() -> new ObservationService(other, clock)).hasMessage("Experimental store unavailable");
        }
        String watchId = mapper.readTree(good).at("/watches/0/id").asText();
        for (String bad : List.of(
                "{\"requests\":[],\"observations\":[]}",
                "{\"watches\":null,\"observations\":[]}",
                good.replace("\"requestId\":\"" + watchId, "\"requestId\":\"" + UUID.randomUUID()),
                good.replace("\"disposition\":\"MATCHED\"", "\"disposition\":\"AMBIGUOUS\""),
                good.replace("2026-01-02T00:00:00Z", "2026-01-09T00:00:00Z"),
                good.replaceFirst("\"amountMinor\":2000", "\"amountMinor\":2001"))) {
            assertThat(bad).isNotEqualTo(good);
            Files.writeString(file, bad);
            try (SnapshotStore damaged = new SnapshotStore(file, mapper)) {
                assertThatThrownBy(() -> new AmountWatchService(damaged, clock, DEVICE)).as(bad).isInstanceOf(IllegalStateException.class);
            }
            assertThat(Files.readString(file)).isEqualTo(bad);
        }
        Files.writeString(file, good);
        open();
    }
}
