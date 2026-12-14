package com.lky.kaipay.merchant.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Only an ACTIVE merchant transacts. SUSPENDED is a temporary stop; INACTIVE is closed. Both can return to ACTIVE, and
 * a closed merchant is never just suspended. Staying in the same status is not a transition.
 */
public enum MerchantStatus {
    ACTIVE,
    SUSPENDED,
    INACTIVE;

    private static final Map<MerchantStatus, Set<MerchantStatus>> ALLOWED_TRANSITIONS = Map.of(
            ACTIVE, EnumSet.of(SUSPENDED, INACTIVE),
            SUSPENDED, EnumSet.of(ACTIVE, INACTIVE),
            INACTIVE, EnumSet.of(ACTIVE)
    );

    public boolean canTransitionTo(MerchantStatus next) {
        return next != null && ALLOWED_TRANSITIONS.get(this).contains(next);
    }
}
