package com.lky.kaipay.integration;

import com.lky.kaipay.common.api.BoundedPageRequest;
import com.lky.kaipay.common.exception.ConflictException;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.integration.MerchantIntegrationService.Account;
import com.lky.kaipay.integration.ReturnUrlStore.ReturnUrl;
import com.lky.kaipay.merchant.domain.MerchantStatus;
import com.lky.kaipay.security.ResourceAccess;
import com.lky.kaipay.webhook.callback.CallbackReason;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * The one address of a merchant to which the payer's page leads back. A merchant user asks for it and one administrator
 * decides. The page reads it anew each time, so a change also reaches links that are already open.
 */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class ReturnUrlService {
    private static final Logger LOG = LoggerFactory.getLogger(ReturnUrlService.class);
    private final ResourceAccess access;
    private final ReturnUrlStore store;
    private final ReturnUrlOrigins origins;

    ReturnUrlService(ResourceAccess access, ReturnUrlStore store, ReturnUrlOrigins origins) {
        this.access = access;
        this.store = store;
        this.origins = origins;
    }

    /** Without the names of administrators. */
    public record ReturnUrlView(UUID id, String url, ReturnUrlState state, Account requestedBy, Instant requestedAt, CallbackReason reasonCode) {
        static ReturnUrlView of(ReturnUrl address) {
            return new ReturnUrlView(address.id(), address.url(), address.state(), address.requestedBy(), address.requestedAt(), address.reasonCode());
        }
    }

    /**
     * enabled says whether this installation leads payers back at all, and allowedOrigins where to. shown is false for an
     * approved address that the operator no longer allows, which payers therefore don't get. refused is an administrator's
     * last rejection or revocation, until the merchant asks again or another address is approved.
     */
    public record ReturnUrlSettings(boolean enabled, List<String> allowedOrigins, ReturnUrlView approved, boolean shown, ReturnUrlView open,
                                    ReturnUrlView refused) {}

    /** requesterInvitedBy knew the setup code of the requester's account; null if an operator made the account. */
    public record AdminReturnUrl(UUID id, UUID merchantId, String merchantName, String url, ReturnUrlState state, Account requestedBy,
                                 Account requesterInvitedBy, Instant requestedAt, Account decidedBy, Instant decidedAt,
                                 Account endedBy, Instant endedAt, CallbackReason reasonCode) {
        static AdminReturnUrl of(ReturnUrl address) {
            return new AdminReturnUrl(address.id(), address.merchantId(), address.merchantName(), address.url(), address.state(),
                    address.requestedBy(), address.invitedBy(), address.requestedAt(), address.decidedBy(), address.decidedAt(),
                    address.endedBy(), address.endedAt(), address.reasonCode());
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReturnUrlSettings settings(UUID merchantId) {
        access.merchant(merchantId);
        var approved = store.approved(merchantId);
        return new ReturnUrlSettings(origins.enabled(), origins.list(), approved.map(ReturnUrlView::of).orElse(null),
                approved.filter(address -> origins.allows(address.url())).isPresent(),
                store.open(merchantId).map(ReturnUrlView::of).orElse(null), store.refused(merchantId).map(ReturnUrlView::of).orElse(null));
    }

    public ReturnUrlView request(UUID merchantId, String url) {
        UUID user = merchantUser(merchantId);
        if (!origins.enabled()) throw new ConflictException(ErrorCode.RETURN_URLS_SWITCHED_OFF, "Return addresses are switched off in this KaiPay installation");
        if (!origins.allows(url)) {
            throw new InvalidRequestException(ErrorCode.RETURN_URL_NOT_ALLOWED, "url must be one of " + String.join(", ", origins.list())
                    + " followed by a path of letters, digits, '_', '-' and '/'");
        }
        if (store.open(merchantId).isPresent()) throw new ConflictException(ErrorCode.RETURN_URL_ALREADY_OPEN, "There is already an open request. Withdraw it first");
        if (store.approved(merchantId).filter(approved -> approved.url().equals(url)).isPresent()) {
            throw new ConflictException(ErrorCode.RETURN_URL_ALREADY_APPROVED, "This address is already approved");
        }
        return ReturnUrlView.of(logged("requested", store.insert(merchantId, url, user), user));
    }

    /** Takes the ID, so a page that is out of date can't end another address than the one it shows. */
    public ReturnUrlView withdraw(UUID merchantId, UUID id) {
        UUID user = merchantUser(merchantId);
        ReturnUrl open = store.open(merchantId).filter(address -> address.id().equals(id))
                .orElseThrow(() -> new ConflictException(ErrorCode.RETURN_URL_NOT_OPEN, "This request is no longer open"));
        return ReturnUrlView.of(end(open, ReturnUrlState.WITHDRAWN, user, null));
    }

    /** Works while return addresses are switched off, so an address can't come back when they are turned on again. */
    public ReturnUrlView remove(UUID merchantId, UUID id) {
        UUID user = merchantUser(merchantId);
        ReturnUrl approved = store.approved(merchantId).filter(address -> address.id().equals(id))
                .orElseThrow(() -> new ConflictException(ErrorCode.RETURN_URL_NOT_APPROVED, "This address is no longer approved"));
        return ReturnUrlView.of(end(approved, ReturnUrlState.REMOVED, user, null));
    }

    @Transactional(readOnly = true)
    public Page<AdminReturnUrl> page(ReturnUrlState state, int page, int size) {
        access.admin();
        if (page > 100) throw new InvalidRequestException(ErrorCode.PAGE_OUT_OF_RANGE, "Page must not exceed 100");
        var pageable = BoundedPageRequest.of(page, size);
        return new PageImpl<>(store.page(state, size, pageable.getOffset()).stream().map(AdminReturnUrl::of).toList(), pageable, store.count(state));
    }

    /** The merchant's earlier address, if any, ends with this one's approval. */
    public AdminReturnUrl approve(UUID id) {
        UUID administrator = administrator();
        MerchantStatus status = store.lockMerchant(store.get(id).merchantId());
        ReturnUrl address = in(ReturnUrlState.REQUESTED, id);
        if (status != MerchantStatus.ACTIVE) throw new ConflictException(ErrorCode.MERCHANT_NOT_ACTIVE, "The merchant is not active");
        if (!origins.allows(address.url())) throw new ConflictException(ErrorCode.RETURN_URL_NO_LONGER_ALLOWED, "The operator does not allow this address");
        store.approved(address.merchantId()).ifPresent(earlier -> end(earlier, ReturnUrlState.REPLACED, administrator, null));
        store.decide(address, ReturnUrlState.APPROVED, administrator, null);
        return AdminReturnUrl.of(logged("approved", store.get(id), administrator));
    }

    public AdminReturnUrl reject(UUID id, CallbackReason reason) {
        UUID administrator = administrator();
        requireReason(reason);
        store.lockMerchant(store.get(id).merchantId());
        store.decide(in(ReturnUrlState.REQUESTED, id), ReturnUrlState.REJECTED, administrator, reason);
        return AdminReturnUrl.of(logged("rejected", store.get(id), administrator));
    }

    /** Also for a suspended merchant. */
    public AdminReturnUrl revoke(UUID id, CallbackReason reason) {
        UUID administrator = administrator();
        requireReason(reason);
        store.lockMerchant(store.get(id).merchantId());
        return AdminReturnUrl.of(end(in(ReturnUrlState.APPROVED, id), ReturnUrlState.REVOKED, administrator, reason));
    }

    /** Read again under the lock. */
    private ReturnUrl in(ReturnUrlState expected, UUID id) {
        ReturnUrl address = store.get(id);
        if (address.state() != expected) throw new ConflictException(ErrorCode.RETURN_URL_STATE_CHANGED, "The return address is already " + address.state());
        return address;
    }

    private ReturnUrl end(ReturnUrl address, ReturnUrlState end, UUID user, CallbackReason reason) {
        store.end(address, end, user, reason);
        return logged("ended", store.get(address.id()), user);
    }

    private static ReturnUrl logged(String what, ReturnUrl address, UUID user) {
        LOG.info("Return address {} returnUrlId={} merchantId={} actorId={} state={}", what, address.id(), address.merchantId(), user, address.state());
        return address;
    }

    private static void requireReason(CallbackReason reason) {
        if (reason == null) throw new InvalidRequestException(ErrorCode.INVALID_REVIEW_REASON, "reasonCode must be one of " + Arrays.toString(CallbackReason.values()));
    }

    /** Checks the user and takes the merchant's lock. */
    private UUID merchantUser(UUID merchantId) {
        access.merchant(merchantId);
        if (store.lockMerchant(merchantId) != MerchantStatus.ACTIVE) throw new ConflictException(ErrorCode.MERCHANT_NOT_ACTIVE, "The merchant is not active");
        return access.principal().id();
    }

    private UUID administrator() {
        access.admin();
        return access.principal().id();
    }
}
