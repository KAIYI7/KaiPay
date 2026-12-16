package com.lky.kaipay.onboarding.domain;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Set;

import static com.lky.kaipay.onboarding.domain.ApplicationStatus.APPROVED;
import static com.lky.kaipay.onboarding.domain.ApplicationStatus.CHANGES_REQUESTED;
import static com.lky.kaipay.onboarding.domain.ApplicationStatus.REJECTED;
import static org.assertj.core.api.Assertions.assertThat;

class ApplicationStatusUnitTest {

    /** The 12 moves of the approved state machine. V14 and OnboardingWorkflowIntegrationTest hold the same list. */
    private static final Set<String> ALLOWED = Set.of(
            "SUBMITTED>IN_REVIEW", "SUBMITTED>REJECTED", "SUBMITTED>WITHDRAWN",
            "IN_REVIEW>PENDING_APPROVAL", "IN_REVIEW>CHANGES_REQUESTED", "IN_REVIEW>REJECTED",
            "PENDING_APPROVAL>APPROVED", "PENDING_APPROVAL>CHANGES_REQUESTED", "PENDING_APPROVAL>REJECTED",
            "CHANGES_REQUESTED>SUBMITTED", "CHANGES_REQUESTED>REJECTED", "CHANGES_REQUESTED>WITHDRAWN");

    @Test
    void onlyTheListedTransitionsAreAllowed() {
        for (ApplicationStatus from : ApplicationStatus.values()) {
            for (ApplicationStatus to : ApplicationStatus.values()) {
                assertThat(from.canTransitionTo(to)).as("%s -> %s", from, to).isEqualTo(ALLOWED.contains(from + ">" + to));
            }
            assertThat(from.canTransitionTo(null)).isFalse();
        }
    }

    @Test
    void everyReasonExplainsADecisionThatNeedsOne() {
        assertThat(Arrays.stream(ReviewReason.values()).map(ReviewReason::decision).distinct())
                .containsExactlyInAnyOrder(CHANGES_REQUESTED, REJECTED, APPROVED);
    }
}
