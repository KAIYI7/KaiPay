package com.lky.kaipay.onboarding.service;

import com.lky.kaipay.common.exception.ConflictException;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.common.exception.InvalidStateTransitionException;
import com.lky.kaipay.merchant.service.MerchantLifecycleService;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.Attribution;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.MerchantRef;
import com.lky.kaipay.onboarding.api.OnboardingViews.AdminApplication;
import com.lky.kaipay.onboarding.api.OnboardingViews.AdminEvent;
import com.lky.kaipay.onboarding.api.OnboardingViews.AdminSummary;
import com.lky.kaipay.onboarding.domain.ApplicationStatus;
import com.lky.kaipay.onboarding.domain.RegistryCheck;
import com.lky.kaipay.onboarding.domain.ReviewReason;
import com.lky.kaipay.onboarding.service.OnboardingStore.Application;
import com.lky.kaipay.security.DemoIdentityStore;
import com.lky.kaipay.security.ResourceAccess;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.UUID;

/** An administrator's review of merchant applications. Approval needs a second administrator and creates the merchant. */
@Service
@Transactional
public class OnboardingReviewService {

    private static final String APPROVAL_REASON = "ONBOARDING_APPROVED";

    private final ResourceAccess access;
    private final OnboardingStore store;
    private final MerchantLifecycleService merchants;
    private final DemoIdentityStore identities;
    private final JdbcTemplate jdbc;
    private final int maxActiveMerchants;

    OnboardingReviewService(ResourceAccess access, OnboardingStore store, MerchantLifecycleService merchants,
                            DemoIdentityStore identities, JdbcTemplate jdbc,
                            @Value("${kaipay.onboarding.max-active-merchants}") int maxActiveMerchants) {
        if (maxActiveMerchants < 1) {
            throw new IllegalArgumentException("kaipay.onboarding.max-active-merchants must be at least 1");
        }
        this.access = access;
        this.store = store;
        this.merchants = merchants;
        this.identities = identities;
        this.jdbc = jdbc;
        this.maxActiveMerchants = maxActiveMerchants;
    }

    @Transactional(readOnly = true)
    public Page<AdminSummary> applications(ApplicationStatus status, int page, int size) {
        admin();
        return store.page(null, status, page, size).map(application -> new AdminSummary(application.id(),
                application.status(), application.version(), application.details().legalName(), application.applicant(),
                application.registryCheck(), application.createdAt(), application.updatedAt()));
    }

    @Transactional(readOnly = true)
    public AdminApplication application(UUID id) {
        admin();
        return view(id);
    }

    public AdminApplication startReview(UUID id, int version) {
        return decide(id, version, ApplicationStatus.IN_REVIEW, null);
    }

    public AdminApplication recommend(UUID id, int version) {
        return decide(id, version, ApplicationStatus.PENDING_APPROVAL, null);
    }

    public AdminApplication requestChanges(UUID id, int version, ReviewReason reasonCode) {
        requireReasonFor(ApplicationStatus.CHANGES_REQUESTED, reasonCode);
        return decide(id, version, ApplicationStatus.CHANGES_REQUESTED, reasonCode);
    }

    public AdminApplication reject(UUID id, int version, ReviewReason reasonCode) {
        requireReasonFor(ApplicationStatus.REJECTED, reasonCode);
        return decide(id, version, ApplicationStatus.REJECTED, reasonCode);
    }

    private AdminApplication decide(UUID id, int version, ApplicationStatus next, ReviewReason reasonCode) {
        UUID admin = admin();
        Application current = store.lock(id, null, version, next);
        store.move(current, next, admin, reasonCode, null);
        return view(id);
    }

    /**
     * Creates the merchant, its default customer, its first status event and the applicant's membership, and marks the
     * application APPROVED, all in this transaction: the merchant exists only if every step succeeded.
     *
     * @param overrideReason required when the registry check did not match, refused when it did
     */
    public AdminApplication approve(UUID id, int version, ReviewReason overrideReason) {
        UUID admin = admin();
        if (overrideReason != null) {
            requireReasonFor(ApplicationStatus.APPROVED, overrideReason);
        }
        Application current = store.lock(id, null, version, ApplicationStatus.APPROVED);
        if (current.recommendedBy().userId().equals(admin)) {
            throw new InvalidStateTransitionException(ErrorCode.SECOND_ADMINISTRATOR_REQUIRED, "You recommended this application, so another administrator must approve it");
        }
        boolean matched = current.registryCheck() == RegistryCheck.MATCH;
        if (matched == (overrideReason != null)) {
            throw new InvalidStateTransitionException(ErrorCode.REVIEW_REASON_MISMATCH, matched ? "The registry check matched, so this approval takes no reasonCode"
                    : "The registry check is " + current.registryCheck() + ", so this approval needs a reasonCode: "
                            + reasonsFor(ApplicationStatus.APPROVED));
        }
        requireRoomForOneMore();
        // Only now: the wait for the lock can take seconds.
        UUID applicant = current.applicant().userId();
        if (identities.findById(applicant).filter(user -> user.enabled() && "MERCHANT".equals(user.role())).isEmpty()) {
            throw new ConflictException(ErrorCode.APPLICANT_NOT_ELIGIBLE, "The applicant's account is disabled or is not a merchant user, so nobody could use the merchant");
        }
        MerchantRef merchant = merchants.create(current.details().legalName(), new Attribution(admin.toString(), APPROVAL_REASON));
        identities.addMembership(applicant, merchant.merchantId());
        store.move(current, ApplicationStatus.APPROVED, admin, overrideReason, merchant.merchantId());
        return view(id);
    }

    private void requireRoomForOneMore() {
        // Without the lock, approvals of two applications could both count one merchant too few. It waits for other
        // writers of merchants, the operator command included, but blocks no read, payment or webhook enrollment.
        try {
            jdbc.execute("SET LOCAL lock_timeout = '5s'");
            jdbc.execute("LOCK TABLE merchants IN SHARE ROW EXCLUSIVE MODE");
        } catch (UncategorizedSQLException failure) {
            // Spring has no category for PostgreSQL's lock_not_available.
            if (!"55P03".equals(failure.getSQLException().getSQLState())) {
                throw failure;
            }
            throw new ConflictException(ErrorCode.MERCHANT_CHANGE_IN_PROGRESS, "Another change to merchants is still running. Nothing was approved; try again");
        }
        Long active = jdbc.queryForObject("SELECT count(*) FROM merchants WHERE status = 'ACTIVE'", Long.class);
        if (active == null || active >= maxActiveMerchants) {
            throw new ConflictException(ErrorCode.ACTIVE_MERCHANT_LIMIT_REACHED, "The limit of " + maxActiveMerchants + " active merchants is reached. The application stays "
                    + ApplicationStatus.PENDING_APPROVAL);
        }
    }

    private UUID admin() {
        access.admin();
        return access.principal().id();
    }

    private AdminApplication view(UUID id) {
        Application application = store.get(id, null);
        var history = store.history(application).stream().map(event ->
                new AdminEvent(event.status(), event.reasonCode(), event.registryCheck(), event.actor(), event.createdAt())).toList();
        // Names need not be unique, but a reviewer should know. The merchant this application created is not news.
        var sameName = merchants.findByName(application.details().legalName()).stream().map(MerchantRef::merchantId)
                .filter(merchant -> !merchant.equals(application.merchantId())).toList();
        return new AdminApplication(application.id(), application.status(), application.version(), application.applicant(),
                application.invitedBy(), application.details(), application.registryCheck(), sameName, application.reasonCode(),
                application.recommendedBy(), application.merchantId(), application.createdAt(), application.updatedAt(), history);
    }

    private static void requireReasonFor(ApplicationStatus decision, ReviewReason reasonCode) {
        if (reasonCode == null || reasonCode.decision() != decision) {
            throw new InvalidRequestException(ErrorCode.INVALID_REVIEW_REASON, "reasonCode must be one of " + reasonsFor(decision));
        }
    }

    private static String reasonsFor(ApplicationStatus decision) {
        return String.join(", ", Arrays.stream(ReviewReason.values()).filter(reason -> reason.decision() == decision)
                .map(Enum::name).toList());
    }
}
