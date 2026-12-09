package com.lky.kaipay.payout.domain;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/** Simulated payout lifecycle: PENDING to PAID or FAILED; both are terminal. */
public enum PayoutStatus {
    PENDING,
    PAID,
    FAILED;

    private static final Map<PayoutStatus, Set<PayoutStatus>> ALLOWED_TRANSITIONS = Map.of(
            PENDING, EnumSet.of(PAID, FAILED),
            PAID, Collections.emptySet(),
            FAILED, Collections.emptySet()
    );

    public boolean canTransitionTo(PayoutStatus next) {
        return next != null && ALLOWED_TRANSITIONS.get(this).contains(next);
    }

    public boolean isTerminal() {
        return this != PENDING;
    }
}
