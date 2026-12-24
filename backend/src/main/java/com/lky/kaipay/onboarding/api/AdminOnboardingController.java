package com.lky.kaipay.onboarding.api;

import com.lky.kaipay.common.api.ApiResponse;
import com.lky.kaipay.onboarding.api.OnboardingRequests.ReviewRequest;
import com.lky.kaipay.onboarding.api.OnboardingRequests.VersionRequest;
import com.lky.kaipay.onboarding.api.OnboardingViews.AdminApplication;
import com.lky.kaipay.onboarding.api.OnboardingViews.AdminSummary;
import com.lky.kaipay.onboarding.domain.ApplicationStatus;
import com.lky.kaipay.onboarding.service.OnboardingReviewService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Administrator review of simulated merchant applications. With invitations and the reviews of callbacks and return addresses, the only administrator routes that change anything. */
@RestController
@RequestMapping("/v1/admin/onboarding/applications")
@RequiredArgsConstructor
public class AdminOnboardingController {

    private final OnboardingReviewService reviews;

    @GetMapping
    public ApiResponse<Page<AdminSummary>> applications(@RequestParam(required = false) ApplicationStatus status,
                                                        @RequestParam(defaultValue = "0") int page,
                                                        @RequestParam(defaultValue = "20") int size,
                                                        @RequestParam Map<String, String> parameters) {
        OnboardingRequests.onlyParameters(parameters, Set.of("status", "page", "size"));
        return ApiResponse.success(reviews.applications(status, page, size));
    }

    @GetMapping("/{applicationId}")
    public ApiResponse<AdminApplication> application(@PathVariable UUID applicationId) {
        return ApiResponse.success(reviews.application(applicationId));
    }

    @PostMapping("/{applicationId}/start-review")
    public ApiResponse<AdminApplication> startReview(@PathVariable UUID applicationId, @Valid @RequestBody VersionRequest request) {
        return ApiResponse.success(reviews.startReview(applicationId, request.version()));
    }

    @PostMapping("/{applicationId}/recommend")
    public ApiResponse<AdminApplication> recommend(@PathVariable UUID applicationId, @Valid @RequestBody VersionRequest request) {
        return ApiResponse.success(reviews.recommend(applicationId, request.version()));
    }

    @PostMapping("/{applicationId}/request-changes")
    public ApiResponse<AdminApplication> requestChanges(@PathVariable UUID applicationId, @Valid @RequestBody ReviewRequest request) {
        return ApiResponse.success(reviews.requestChanges(applicationId, request.version(), request.reasonCode()));
    }

    @PostMapping("/{applicationId}/reject")
    public ApiResponse<AdminApplication> reject(@PathVariable UUID applicationId, @Valid @RequestBody ReviewRequest request) {
        return ApiResponse.success(reviews.reject(applicationId, request.version(), request.reasonCode()));
    }

    @PostMapping("/{applicationId}/approve")
    public ApiResponse<AdminApplication> approve(@PathVariable UUID applicationId, @Valid @RequestBody ReviewRequest request) {
        return ApiResponse.success(reviews.approve(applicationId, request.version(), request.reasonCode()));
    }
}
