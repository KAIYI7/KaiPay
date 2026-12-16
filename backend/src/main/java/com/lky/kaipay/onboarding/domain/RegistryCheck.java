package com.lky.kaipay.onboarding.domain;

/**
 * Result of the simulated business registry check. It calls nothing: two reserved registration numbers fail and every
 * other one matches. It is evidence for the reviewer and decides nothing by itself.
 */
public enum RegistryCheck {
    MATCH,
    NAME_MISMATCH,
    NOT_FOUND;

    static final String NOT_FOUND_NUMBER = "SIM-40400000";
    static final String NAME_MISMATCH_NUMBER = "SIM-40900000";

    public static RegistryCheck of(String registrationNumber) {
        return switch (registrationNumber) {
            case NOT_FOUND_NUMBER -> NOT_FOUND;
            case NAME_MISMATCH_NUMBER -> NAME_MISMATCH;
            default -> MATCH;
        };
    }
}
