package com.lky.kaipay.onboarding.api;

import com.lky.kaipay.common.api.ApiResponse;
import com.lky.kaipay.onboarding.api.OnboardingRequests.ResubmitRequest;
import com.lky.kaipay.onboarding.api.OnboardingRequests.SubmitRequest;
import com.lky.kaipay.onboarding.api.OnboardingRequests.VersionRequest;
import com.lky.kaipay.onboarding.api.OnboardingViews.ApplicantApplication;
import com.lky.kaipay.onboarding.api.OnboardingViews.ApplicantSummary;
import com.lky.kaipay.onboarding.service.OnboardingApplicantService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** A merchant user's own simulated merchant applications. The user needs no merchant yet, so there is no X-Merchant-Id. */
@RestController
@RequestMapping("/v1/onboarding/applications")
@RequiredArgsConstructor
public class OnboardingController {

    private final OnboardingApplicantService applications;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<ApplicantApplication> submit(@Valid @RequestBody SubmitRequest request) {
        return ApiResponse.success(applications.submit(request.details()));
    }

    @GetMapping
    public ApiResponse<Page<ApplicantSummary>> applications(@RequestParam(defaultValue = "0") int page,
                                                            @RequestParam(defaultValue = "20") int size,
                                                            @RequestParam Map<String, String> parameters) {
        OnboardingRequests.onlyParameters(parameters, Set.of("page", "size"));
        return ApiResponse.success(applications.applications(page, size));
    }

    @GetMapping("/{applicationId}")
    public ApiResponse<ApplicantApplication> application(@PathVariable UUID applicationId) {
        return ApiResponse.success(applications.application(applicationId));
    }

    @PostMapping("/{applicationId}/resubmit")
    public ApiResponse<ApplicantApplication> resubmit(@PathVariable UUID applicationId, @Valid @RequestBody ResubmitRequest request) {
        return ApiResponse.success(applications.resubmit(applicationId, request.version(), request.details()));
    }

    @PostMapping("/{applicationId}/withdraw")
    public ApiResponse<ApplicantApplication> withdraw(@PathVariable UUID applicationId, @Valid @RequestBody VersionRequest request) {
        return ApiResponse.success(applications.withdraw(applicationId, request.version()));
    }
}
