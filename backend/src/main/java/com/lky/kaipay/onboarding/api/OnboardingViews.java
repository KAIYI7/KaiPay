package com.lky.kaipay.onboarding.api;

import com.lky.kaipay.onboarding.domain.ApplicationDetails;
import com.lky.kaipay.onboarding.domain.ApplicationStatus;
import com.lky.kaipay.onboarding.domain.RegistryCheck;
import com.lky.kaipay.onboarding.domain.ReviewReason;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Explicit browser contract for simulated merchant applications. Applicants and administrators get separate types. */
public final class OnboardingViews {
    private OnboardingViews() {}

    public record ApplicantSummary(UUID applicationId, ApplicationStatus status, int version, String legalName,
                                   Instant createdAt, Instant updatedAt) {}

    /** reasonCode explains a request for changes or a rejection. merchantId and customerId are set once approved. */
    public record ApplicantApplication(UUID applicationId, ApplicationStatus status, int version, ApplicationDetails details,
                                       ReviewReason reasonCode, UUID merchantId, UUID customerId, Instant createdAt,
                                       Instant updatedAt, List<ApplicantEvent> history) {}

    public record ApplicantEvent(ApplicationStatus status, ReviewReason reasonCode, Instant createdAt) {}

    public record AdminSummary(UUID applicationId, ApplicationStatus status, int version, String legalName, Account applicant,
                               RegistryCheck registryCheck, Instant createdAt, Instant updatedAt) {}

    /** merchantsWithSameName lists other merchants only. recommendedBy cannot approve; it is set from the recommendation on. */
    public record AdminApplication(UUID applicationId, ApplicationStatus status, int version, Account applicant,
                                   ApplicationDetails details, RegistryCheck registryCheck, List<UUID> merchantsWithSameName,
                                   ReviewReason reasonCode, Account recommendedBy, UUID merchantId, Instant createdAt,
                                   Instant updatedAt, List<AdminEvent> history) {}

    /** registryCheck is set for submissions only: the result for the details sent at that time. */
    public record AdminEvent(ApplicationStatus status, ReviewReason reasonCode, RegistryCheck registryCheck, Account actor,
                             Instant createdAt) {}

    public record Account(UUID userId, String username) {}
}
