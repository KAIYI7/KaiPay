package com.lky.kaipay.security;

import com.lky.kaipay.security.DemoSandboxes.Limits;
import com.lky.kaipay.security.DemoSandboxes.Refusal;
import com.lky.kaipay.security.DemoSandboxes.Use;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DemoSandboxesUnitTest {
    private static final Duration IDLE = Duration.ofMinutes(20), LIFETIME = Duration.ofHours(2);
    private int sessions;
    private long now = Long.MAX_VALUE - 5; // System.nanoTime() may overflow
    private DemoSandboxes sandboxes = with(new Limits(4, 2, 3, 8, 2, IDLE, LIFETIME));

    private DemoSandboxes with(Limits limits) { return new DemoSandboxes(limits, () -> now); }
    private void pass(Duration time) { now += time.toNanos(); }
    private DemoSandboxes.Place ask(String visitor, UUID replaced) { return sandboxes.start(visitor, "session " + sessions++, replaced); }
    private UUID start(String visitor) {
        var place = ask(visitor, null);
        assertThat(place.refusal()).isNull();
        assertThat(place.user()).isNotNull();
        return place.user();
    }
    private void refused(String visitor, Refusal refusal, Duration retryAfter) {
        var place = ask(visitor, null);
        assertThat(place.user()).isNull();
        assertThat(place.refusal()).isEqualTo(refusal);
        assertThat(place.retryAfterSeconds()).isEqualTo(retryAfter.toSeconds());
    }

    @Test void oneVisitorCannotTakeEveryPlaceAndOthersStillGetIn() {
        UUID first = start("a");
        pass(Duration.ofMinutes(5));
        start("a");
        refused("a", Refusal.VISITOR, Duration.ofMinutes(15)); // when the first one ends by itself
        start("b");

        sandboxes.end(first);
        start("a");
        // Three starts in this hour are enough, whether or not a place is free.
        sandboxes.end(first);
        // Both limits apply. One place is free in 20 minutes, but only the hour helps.
        refused("a", Refusal.VISITOR, Duration.ofMinutes(55));
        assertThat(sandboxes.active()).isEqualTo(3);
    }

    @Test void theHourlyLimitEndsAnHourAfterTheFirstStart() {
        for (int i = 0; i < 3; i++) { sandboxes.end(start("a")); pass(Duration.ofMinutes(10)); }
        refused("a", Refusal.VISITOR, Duration.ofMinutes(30));
        pass(Duration.ofMinutes(30));
        sandboxes.end(start("a"));
        refused("a", Refusal.VISITOR, Duration.ofMinutes(10));
    }

    @Test void whenEveryPlaceIsTakenTheNextFreeOneIsForAnybody() {
        for (String visitor : List.of("a", "b", "c", "d")) { start(visitor); pass(Duration.ofMinutes(1)); }
        refused("e", Refusal.FULL, Duration.ofMinutes(16));
        pass(Duration.ofMinutes(16));
        start("e");
        assertThat(sandboxes.active()).isEqualTo(4);
    }

    @Test void startsOfAllVisitorsTogetherAreBounded() {
        for (int i = 0; i < 8; i++) sandboxes.end(start("visitor " + i));
        refused("another", Refusal.FULL, Duration.ofHours(1));
        pass(Duration.ofHours(1));
        start("another");
    }

    @Test void aSandboxEndsWithoutUseAndAfterItsLifetimeInAnyCase() {
        UUID unused = start("a");
        pass(IDLE.minusNanos(1));
        assertThat(sandboxes.use(unused, false)).isEqualTo(Use.ALLOWED);
        pass(IDLE);
        assertThat(sandboxes.use(unused, false)).isEqualTo(Use.ENDED);
        assertThat(sandboxes.active()).isZero();

        UUID busy = start("a");
        for (int i = 0; i < 11; i++) {
            pass(Duration.ofMinutes(10));
            assertThat(sandboxes.use(busy, false)).isEqualTo(Use.ALLOWED);
        }
        // Its place is free ten minutes later, however busy it is.
        pass(Duration.ofMinutes(10));
        assertThat(sandboxes.use(busy, true)).isEqualTo(Use.ENDED);
        assertThat(sandboxes.use(busy, false)).isEqualTo(Use.ENDED);
        assertThat(sandboxes.use(UUID.randomUUID(), false)).isEqualTo(Use.ENDED);
    }

    @Test void oneVisitorNeverHoldsMoreThanTheirShareHoweverLongTheyTry() {
        List<UUID> mine = new ArrayList<>();
        for (int minute = 0; minute < 12 * 60; minute += 5) {
            var place = ask("a", null);
            if (place.user() != null) mine.add(place.user());
            mine.forEach(user -> sandboxes.use(user, false));
            pass(Duration.ofMinutes(5));
            assertThat(sandboxes.active()).isLessThanOrEqualTo(2);
        }
        start("b");
    }

    @Test void actionsAreCountedAndReadingIsNot() {
        UUID user = start("a");
        for (int i = 0; i < 100; i++) assertThat(sandboxes.use(user, false)).isEqualTo(Use.ALLOWED);
        assertThat(sandboxes.use(user, true)).isEqualTo(Use.ALLOWED);
        assertThat(sandboxes.use(user, true)).isEqualTo(Use.ALLOWED);
        assertThat(sandboxes.use(user, true)).isEqualTo(Use.ACTIONS_USED_UP);
        assertThat(sandboxes.use(user, false)).isEqualTo(Use.ALLOWED);
        assertThat(sandboxes.use(start("a"), true)).isEqualTo(Use.ALLOWED);
    }

    @Test void startingOverNeedsNoFreePlaceAndARefusalKeepsTheOldSandbox() {
        start("a");
        UUID current = start("a");
        var next = ask("a", current);
        assertThat(next.user()).isNotNull();
        sandboxes.end(current);
        assertThat(sandboxes.active()).isEqualTo(2);

        assertThat(ask("a", next.user()).refusal()).isEqualTo(Refusal.VISITOR); // three starts already
        assertThat(sandboxes.use(next.user(), true)).isEqualTo(Use.ALLOWED);
    }

    @Test void aFailedStartCostsNothing() {
        for (int i = 0; i < 20; i++) sandboxes.cancel(start("a"));
        assertThat(sandboxes.active()).isZero();
        start("a");
        start("a");
    }

    @Test void anUnknownVisitorIsRefused() {
        refused(null, Refusal.VISITOR, Duration.ofMinutes(1));
    }

    @Test void oneSessionStartsOneSandbox() {
        UUID user = sandboxes.start("a", "session", null).user();
        assertThat(sandboxes.start("a", "session", null)).isSameAs(DemoSandboxes.REPEATED);
        assertThat(sandboxes.start("a", "session", user)).isSameAs(DemoSandboxes.REPEATED);
        assertThat(sandboxes.active()).isEqualTo(1);
        // After a failure the visitor presses the button again.
        sandboxes.cancel(user);
        assertThat(sandboxes.start("a", "session", null).user()).isNotNull();
    }

    @Test void whileAnOldSandboxIsBeingReplacedTheWaitIsStillRight() {
        // Three count until the old one is ended, so two have to end.
        sandboxes = with(new Limits(4, 2, 9, 9, 2, IDLE, LIFETIME));
        UUID old = start("a");
        pass(Duration.ofMinutes(5));
        start("a");
        pass(Duration.ofMinutes(5));
        assertThat(ask("a", old).user()).isNotNull();
        refused("a", Refusal.VISITOR, Duration.ofMinutes(15));
    }

    @Test void competingStartsNeverExceedAnyLimit() throws Exception {
        sandboxes = with(new Limits(20, 3, 5, 100, 2, IDLE, LIFETIME));
        var gate = new CountDownLatch(1);
        Map<String, List<Future<UUID>>> attempts = new HashMap<>();
        try (var pool = Executors.newFixedThreadPool(16)) {
            for (int i = 0; i < 64; i++) {
                String visitor = "visitor " + i % 8, session = "session " + i;
                attempts.computeIfAbsent(visitor, name -> new ArrayList<>())
                        .add(pool.submit(() -> { gate.await(); return sandboxes.start(visitor, session, null).user(); }));
            }
            gate.countDown();
            int total = 0;
            for (var mine : attempts.values()) {
                int started = 0;
                for (var attempt : mine) if (attempt.get() != null) started++;
                assertThat(started).isLessThanOrEqualTo(3);
                total += started;
            }
            assertThat(total).isEqualTo(20);
        }
        assertThat(sandboxes.active()).isEqualTo(20);
    }

    @Test void limitsThatContradictEachOtherAreRefused() {
        assertThatThrownBy(() -> new Limits(2, 3, 5, 600, 50, IDLE, LIFETIME)).isInstanceOf(IllegalArgumentException.class);
        // A low total for the hour would be one more way to close the demo.
        assertThatThrownBy(() -> new Limits(60, 3, 5, 59, 50, IDLE, LIFETIME)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Limits(60, 3, 5, 600, 0, IDLE, LIFETIME)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Limits(60, 3, 5, 600, 50, LIFETIME, IDLE)).isInstanceOf(IllegalArgumentException.class);
    }
}
