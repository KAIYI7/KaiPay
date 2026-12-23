package com.lky.kaipay.webhook.callback;

import com.lky.kaipay.common.api.BoundedPageRequest;
import com.lky.kaipay.common.exception.ConflictException;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.merchant.domain.MerchantStatus;
import com.lky.kaipay.security.ResourceAccess;
import com.lky.kaipay.webhook.callback.CallbackStore.Account;
import com.lky.kaipay.webhook.callback.CallbackStore.Callback;
import com.lky.kaipay.webhook.delivery.LocalWebhookOrigins;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;

/**
 * An administrator decides where KaiPay may send a merchant's events. One is enough: the request always comes from a
 * merchant user. The administrator never sees or makes the signing secret.
 */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class CallbackReviewService {
    private static final Logger LOG = LoggerFactory.getLogger(CallbackReviewService.class);
    private final ResourceAccess access;
    private final CallbackStore store;
    private final LocalWebhookOrigins origins;

    CallbackReviewService(ResourceAccess access, CallbackStore store, LocalWebhookOrigins origins) {
        this.access = access;
        this.store = store;
        this.origins = origins;
    }

    /** requesterInvitedBy knew the setup code of the requester's account; null if an operator made the account. */
    public record AdminCallback(UUID id, UUID merchantId, String merchantName, String url, CallbackState state, boolean rotation,
                                Account requestedBy, Account requesterInvitedBy, Instant requestedAt, Account decidedBy, Instant decidedAt,
                                Account endedBy, Instant endedAt, CallbackReason reasonCode) {
        static AdminCallback of(Callback callback) {
            return new AdminCallback(callback.id(), callback.merchantId(), callback.merchantName(), callback.url(), callback.state(),
                    callback.rotates() != null, callback.requestedBy(), callback.invitedBy(), callback.requestedAt(), callback.decidedBy(),
                    callback.decidedAt(), callback.endedBy(), callback.endedAt(), callback.reasonCode());
        }
    }

    @Transactional(readOnly = true)
    public Page<AdminCallback> callbacks(CallbackState state, int page, int size) {
        access.admin();
        if (page > 100) throw new InvalidRequestException(ErrorCode.PAGE_OUT_OF_RANGE, "Page must not exceed 100");
        var pageable = BoundedPageRequest.of(page, size);
        return new PageImpl<>(store.page(state, size, pageable.getOffset()).stream().map(AdminCallback::of).toList(), pageable, store.count(state));
    }

    public AdminCallback approve(UUID id) {
        UUID administrator = administrator();
        Callback callback = locked(id, Set.of(CallbackState.REQUESTED), true);
        try { origins.endpoint(callback.url()); }
        catch (IllegalArgumentException refused) { throw new ConflictException(ErrorCode.CALLBACK_ADDRESS_WITHDRAWN, "The operator does not allow this address"); }
        store.decide(callback, CallbackState.APPROVED, administrator, null);
        return changed(callback, administrator);
    }

    public AdminCallback reject(UUID id, CallbackReason reason) {
        UUID administrator = administrator();
        requireReason(reason);
        Callback callback = locked(id, Set.of(CallbackState.REQUESTED), false);
        store.decide(callback, CallbackState.REJECTED, administrator, reason);
        return changed(callback, administrator);
    }

    /**
     * Ends an approval that isn't active yet, a running callback, or a disabled one that the merchant could set up again,
     * also of a suspended merchant. The merchant can't continue with this address without a new review, so a new secret
     * being set up for it ends too. Who disabled a callback stays on its retired endpoint.
     */
    public AdminCallback revoke(UUID id, CallbackReason reason) {
        UUID administrator = administrator();
        requireReason(reason);
        Callback callback = locked(id, Set.of(CallbackState.APPROVED, CallbackState.ACTIVATED, CallbackState.DISABLED), false);
        store.end(callback, CallbackState.REVOKED, administrator, reason);
        store.open(callback.merchantId()).filter(open -> callback.id().equals(open.rotates())).ifPresent(rotation -> {
            store.end(rotation, CallbackState.REVOKED, administrator, reason);
            changed(rotation, administrator);
        });
        return changed(callback, administrator);
    }

    private Callback locked(UUID id, Set<CallbackState> expected, boolean activeMerchantOnly) {
        // Which merchant it belongs to never changes; everything else is read again under the lock.
        MerchantStatus status = store.lockMerchant(store.get(id).merchantId());
        Callback callback = store.get(id);
        if (!expected.contains(callback.state())) throw new ConflictException(ErrorCode.CALLBACK_STATE_CHANGED, "The callback is already " + callback.state());
        if (activeMerchantOnly && status != MerchantStatus.ACTIVE) throw new ConflictException(ErrorCode.MERCHANT_NOT_ACTIVE, "The merchant is not active");
        return callback;
    }

    private AdminCallback changed(Callback before, UUID administrator) {
        Callback after = store.get(before.id());
        LOG.info("Callback reviewed callbackId={} merchantId={} actorId={} state={}", after.id(), after.merchantId(), administrator, after.state());
        return AdminCallback.of(after);
    }

    private static void requireReason(CallbackReason reason) {
        if (reason == null) throw new InvalidRequestException(ErrorCode.INVALID_REVIEW_REASON, "reasonCode must be one of " + Arrays.toString(CallbackReason.values()));
    }

    private UUID administrator() {
        access.admin();
        return access.principal().id();
    }
}
