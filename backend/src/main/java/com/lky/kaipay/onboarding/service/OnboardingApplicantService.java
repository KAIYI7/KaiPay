package com.lky.kaipay.onboarding.service;

import com.lky.kaipay.common.exception.ConflictException;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.merchant.service.MerchantLifecycleService;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.MerchantRef;
import com.lky.kaipay.onboarding.api.OnboardingViews.ApplicantApplication;
import com.lky.kaipay.onboarding.api.OnboardingViews.ApplicantEvent;
import com.lky.kaipay.onboarding.api.OnboardingViews.ApplicantSummary;
import com.lky.kaipay.onboarding.domain.ApplicationDetails;
import com.lky.kaipay.onboarding.domain.ApplicationStatus;
import com.lky.kaipay.onboarding.domain.ReviewReason;
import com.lky.kaipay.onboarding.service.OnboardingStore.Application;
import com.lky.kaipay.security.ResourceAccess;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * A merchant user's own applications. Every query is limited to the signed-in user, so another user's application
 * looks like a missing one. The views leave out who reviewed and what the registry check said.
 */
@Service
@Transactional
public class OnboardingApplicantService {

    private final ResourceAccess access;
    private final OnboardingStore store;
    private final MerchantLifecycleService merchants;

    OnboardingApplicantService(ResourceAccess access, OnboardingStore store, MerchantLifecycleService merchants) {
        this.access = access;
        this.store = store;
        this.merchants = merchants;
    }

    public ApplicantApplication submit(ApplicationDetails details) {
        UUID user = access.merchantUser().id();
        UUID id = store.insert(user, details).orElseThrow(() -> new ConflictException(ErrorCode.APPLICATION_ALREADY_OPEN, "You already have an open application"
                + store.findOpen(user).map(open -> ": " + open).orElse("")));
        return view(store.get(id, user));
    }

    /** Replaces the details, runs the registry check again and puts the application back in the review queue. */
    public ApplicantApplication resubmit(UUID id, int version, ApplicationDetails details) {
        UUID user = access.merchantUser().id();
        Application current = store.lock(id, user, version, ApplicationStatus.SUBMITTED);
        store.replaceDetails(id, details);
        store.move(current, ApplicationStatus.SUBMITTED, user, null, null);
        return view(store.get(id, user));
    }

    public ApplicantApplication withdraw(UUID id, int version) {
        UUID user = access.merchantUser().id();
        Application current = store.lock(id, user, version, ApplicationStatus.WITHDRAWN);
        store.move(current, ApplicationStatus.WITHDRAWN, user, null, null);
        return view(store.get(id, user));
    }

    @Transactional(readOnly = true)
    public Page<ApplicantSummary> applications(int page, int size) {
        return store.page(access.merchantUser().id(), null, page, size).map(application -> new ApplicantSummary(
                application.id(), application.status(), application.version(), application.details().legalName(),
                application.createdAt(), application.updatedAt()));
    }

    @Transactional(readOnly = true)
    public ApplicantApplication application(UUID id) {
        return view(store.get(id, access.merchantUser().id()));
    }

    private ApplicantApplication view(Application application) {
        var history = store.history(application).stream().map(event ->
                new ApplicantEvent(event.status(), visible(event.reasonCode()), event.createdAt())).toList();
        // The first payment needs the customer ID and no other page shows it before then.
        UUID customerId = application.merchantId() == null ? null
                : merchants.find(application.merchantId()).map(MerchantRef::customerId).orElse(null);
        return new ApplicantApplication(application.id(), application.status(), application.version(), application.details(),
                visible(application.reasonCode()), application.merchantId(), customerId, application.createdAt(),
                application.updatedAt(), history);
    }

    /** A reason given for an approval is an override of the registry check, which applicants do not see. */
    private static ReviewReason visible(ReviewReason reasonCode) {
        return reasonCode == null || reasonCode.decision() == ApplicationStatus.APPROVED ? null : reasonCode;
    }
}
