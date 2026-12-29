package com.lky.kaipay.security;

import com.lky.kaipay.sharedstate.SharedLimits;
import com.lky.kaipay.sharedstate.SharedStateFixtures;
import com.lky.kaipay.sharedstate.SharedStateUnavailableException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What this process does with the answer of the shared count. The count itself is tested on a real Redis. */
class SharedLoginAdmissionUnitTest {
    private static final Duration WINDOW = Duration.ofMinutes(1);
    private final List<List<SharedLimits.Budget>> asked = new ArrayList<>();
    private Duration answer = Duration.ZERO;
    private boolean down;
    private long now;
    private final SharedLimits shared = (window, budgets) -> {
        asked.add(budgets);
        if (down) throw SharedStateFixtures.outage();
        return answer;
    };

    private LoginAdmission limiter(int peer, int total, int concurrent, int capacity, boolean refuseWithoutShared) {
        return new LoginAdmission(peer, total, concurrent, capacity, WINDOW, () -> now, shared, "login", refuseWithoutShared);
    }

    @Test void asksForTheTotalAndTheAddressTogether() {
        limiter(3, 7, 1, 1, true).acquire("192.0.2.1").permit().close();
        assertThat(asked).containsExactly(List.of(new SharedLimits.Budget("login:total", 7), new SharedLimits.Budget("login:peer:192.0.2.1", 3)));
    }
    @Test void anAttemptRefusedHereIsNotCountedForTheOthers() {
        var limiter = limiter(1, 2, 1, 4, true);
        var running = limiter.acquire("a").permit();
        assertThat(limiter.acquire("b").permit()).as("no free slot").isNull();
        running.close();
        assertThat(limiter.acquire("a").permit()).as("address used up").isNull();
        assertThat(limiter.acquire(null).permit()).as("no address").isNull();
        assertThat(asked).hasSize(1);
    }
    @Test void aRefusalByTheOthersGivesTheSlotAndTheCountBack() {
        var limiter = limiter(1, 1, 1, 4, true);
        answer = Duration.ofMillis(1200);
        for (String address : List.of("a", "b")) {
            var refused = limiter.acquire(address);
            assertThat(refused.permit()).isNull();
            assertThat(refused.retryAfterSeconds()).isEqualTo(2);
        }
        answer = Duration.ZERO;
        assertThat(limiter.acquire("c").permit()).isNotNull();
    }
    @Test void repeatingARefusedAttemptTakesNeitherASlotNorACallToRedis() {
        var limiter = limiter(2, 10, 1, 4, true);
        answer = WINDOW.minusSeconds(1);
        assertThat(limiter.acquire("a").permit()).isNull();
        answer = Duration.ZERO;
        var running = limiter.acquire("b").permit();
        now = Duration.ofSeconds(10).toNanos();
        assertThat(limiter.acquire("a").retryAfterSeconds()).as("the refusal, not the missing slot").isEqualTo(49);
        assertThat(asked).hasSize(2);
        running.close();
        now = WINDOW.minusSeconds(1).toNanos();
        limiter.acquire("b").permit().close();
        assertThat(limiter.peerCount()).as("the refusal is over and takes no room").isEqualTo(1);
        assertThat(limiter.acquire("a").permit()).isNotNull();
    }
    @Test void aRefusalLastsLongerThanTheWindowInWhichItStarted() {
        var limiter = limiter(2, 10, 4, 4, true);
        limiter.acquire("a").permit().close();
        now = Duration.ofSeconds(50).toNanos();
        answer = Duration.ofSeconds(30);
        limiter.acquire("a");
        answer = Duration.ZERO;
        now = Duration.ofSeconds(70).toNanos();
        assertThat(limiter.acquire("a").retryAfterSeconds()).isEqualTo(10);
        now = Duration.ofSeconds(80).toNanos();
        assertThat(limiter.acquire("a").permit()).isNotNull();
    }
    @Test void anOutageRefusesWhereTheSharedCountMustBeKnown() {
        var limiter = limiter(1, 1, 1, 1, true);
        down = true;
        for (int i = 0; i < 3; i++) assertThatThrownBy(() -> limiter.acquire("a")).isInstanceOf(SharedStateUnavailableException.class);
        assertThat(limiter.peerCount()).isZero();
        down = false;
        assertThat(limiter.acquire("a").permit()).as("the outage used nothing up").isNotNull();
    }
    @Test void anAttemptGivenBackIsTakenOutOfThisCountOnly() {
        var limiter = limiter(1, 1, 1, 1, true);
        for (int i = 0; i < 2; i++) limiter.acquire("a").permit().giveBack();
        assertThat(asked).as("the shared count is asked each time and is told nothing back").hasSize(2);
        assertThat(limiter.peerCount()).isZero();
        assertThat(limiter.acquire("a").permit()).isNotNull();
        assertThat(limiter.acquire("a").permit()).as("a kept attempt still counts").isNull();
    }
    @Test void otherwiseThisProcessCountsAloneDuringAnOutage() {
        var limiter = limiter(2, 10, 4, 4, false);
        down = true;
        assertThat(limiter.acquire("a").permit()).isNotNull();
        assertThat(limiter.acquire("a").permit()).isNotNull();
        assertThat(limiter.acquire("a").permit()).isNull();
    }
    @Test void theRealSignInLimitMustBeKnown() {
        var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        beans.registerSingleton("limits", shared);
        var limiter = new SecurityConfiguration().loginAdmission(new org.springframework.mock.env.MockEnvironment(), beans.getBeanProvider(SharedLimits.class));
        down = true;
        assertThatThrownBy(() -> limiter.acquire("a")).isInstanceOf(SharedStateUnavailableException.class);
    }
}
