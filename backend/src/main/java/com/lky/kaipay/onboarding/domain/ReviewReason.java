package com.lky.kaipay.onboarding.domain;

/** Why an administrator decided as they did. Fixed codes only: there is no free text to leak or sanitize. */
public enum ReviewReason {
    LEGAL_NAME_UNCLEAR(ApplicationStatus.CHANGES_REQUESTED),
    REGISTRATION_NUMBER_INCORRECT(ApplicationStatus.CHANGES_REQUESTED),
    BUSINESS_DETAILS_UNCLEAR(ApplicationStatus.CHANGES_REQUESTED),

    REGISTRATION_NOT_VERIFIED(ApplicationStatus.REJECTED),
    BUSINESS_NOT_SUPPORTED(ApplicationStatus.REJECTED),
    DUPLICATE_APPLICATION(ApplicationStatus.REJECTED),

    /** Overrides: approval although the registry check did not match. Only administrators see these. */
    NAME_VARIATION_ACCEPTED(ApplicationStatus.APPROVED),
    REGISTRATION_CONFIRMED_MANUALLY(ApplicationStatus.APPROVED);

    private final ApplicationStatus decision;

    ReviewReason(ApplicationStatus decision) {
        this.decision = decision;
    }

    /** The only decision this code can explain. */
    public ApplicationStatus decision() {
        return decision;
    }
}
