package com.lky.kaipay.onboarding.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * States of a simulated merchant application. The applicant resubmits or withdraws; administrators do the rest.
 * Only APPROVED creates a merchant. APPROVED, REJECTED and WITHDRAWN are final.
 */
public enum ApplicationStatus {
    SUBMITTED,
    IN_REVIEW,
    PENDING_APPROVAL,
    CHANGES_REQUESTED,
    APPROVED,
    REJECTED,
    WITHDRAWN;

    private static final Map<ApplicationStatus, Set<ApplicationStatus>> ALLOWED_TRANSITIONS = Map.of(
            SUBMITTED, EnumSet.of(IN_REVIEW, REJECTED, WITHDRAWN),
            IN_REVIEW, EnumSet.of(PENDING_APPROVAL, CHANGES_REQUESTED, REJECTED),
            PENDING_APPROVAL, EnumSet.of(APPROVED, CHANGES_REQUESTED, REJECTED),
            CHANGES_REQUESTED, EnumSet.of(SUBMITTED, REJECTED, WITHDRAWN),
            APPROVED, EnumSet.noneOf(ApplicationStatus.class),
            REJECTED, EnumSet.noneOf(ApplicationStatus.class),
            WITHDRAWN, EnumSet.noneOf(ApplicationStatus.class)
    );

    public boolean canTransitionTo(ApplicationStatus next) {
        return next != null && ALLOWED_TRANSITIONS.get(this).contains(next);
    }
}
