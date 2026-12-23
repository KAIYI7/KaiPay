package com.lky.kaipay.onboarding.api;

import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.onboarding.domain.ApplicationDetails;
import com.lky.kaipay.onboarding.domain.ReviewReason;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;

import java.util.Map;
import java.util.Set;

/** Request bodies. version is the application version the caller saw; a stale one is refused with 409. */
final class OnboardingRequests {
    private OnboardingRequests() {}

    private static final String SYNTHETIC = "detailsSynthetic must be confirmed: use made-up details only";
    private static final String COMPLETE = "detailsComplete must be confirmed";

    /** A mistyped or empty filter must not quietly list everything. */
    static void onlyParameters(Map<String, String> parameters, Set<String> allowed) {
        if (!allowed.containsAll(parameters.keySet()) || parameters.values().stream().anyMatch(String::isBlank)) {
            throw new InvalidRequestException(ErrorCode.UNSUPPORTED_QUERY_PARAMETER, "Unsupported or empty application query parameter");
        }
    }

    record SubmitRequest(@NotNull(message = "details are required") @Valid ApplicationDetails details,
                         @AssertTrue(message = SYNTHETIC) boolean detailsSynthetic,
                         @AssertTrue(message = COMPLETE) boolean detailsComplete) {}

    record ResubmitRequest(@NotNull(message = "version is required") Integer version,
                           @NotNull(message = "details are required") @Valid ApplicationDetails details,
                           @AssertTrue(message = SYNTHETIC) boolean detailsSynthetic,
                           @AssertTrue(message = COMPLETE) boolean detailsComplete) {}

    record VersionRequest(@NotNull(message = "version is required") Integer version) {}

    /** Which codes fit, and whether one is needed, depends on the action. */
    record ReviewRequest(@NotNull(message = "version is required") Integer version, ReviewReason reasonCode) {}
}
