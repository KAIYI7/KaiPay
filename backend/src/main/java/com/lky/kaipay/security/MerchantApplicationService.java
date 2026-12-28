package com.lky.kaipay.security;

import com.lky.kaipay.common.exception.ConflictException;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.integration.IntegrationPaymentStore;
import com.lky.kaipay.ledger.api.dto.MerchantBalanceResponse;
import com.lky.kaipay.ledger.service.MerchantBalanceService;
import com.lky.kaipay.payment.api.dto.CreatePaymentRequest;
import com.lky.kaipay.payment.api.dto.PaymentResponse;
import com.lky.kaipay.payment.domain.PaymentStatus;
import com.lky.kaipay.payment.service.PaymentService;
import com.lky.kaipay.refund.api.dto.CreateRefundRequest;
import com.lky.kaipay.refund.api.dto.RefundResponse;
import com.lky.kaipay.refund.service.RefundService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/** Browser business operations. Checks precede cached replies and all financial work. */
@Service
@RequiredArgsConstructor
public class MerchantApplicationService {
    private final ResourceAccess access;
    private final PaymentService payments;
    private final RefundService refunds;
    private final MerchantBalanceService balances;
    // As long as the columns that store the keys. The key of a capture is not stored.
    private static final int PAYMENT_KEY_LENGTH = 100;
    private static final int REFUND_KEY_LENGTH = 255;
    public PaymentResponse createPayment(UUID merchant, String key, CreatePaymentRequest request) {
        access.merchant(merchant);
        // For every merchant: one such payment under another merchant's integration ID would block that integration.
        if (key.startsWith(IntegrationPaymentStore.KEY_PREFIX)) {
            throw new InvalidRequestException(ErrorCode.RESERVED_IDEMPOTENCY_KEY, "Idempotency-Key must not start with " + IntegrationPaymentStore.KEY_PREFIX);
        }
        // The consumer refuses an event with a blank key, so such a payment would stay CREATED for good.
        if (key.isBlank()) {
            throw new InvalidRequestException(ErrorCode.INVALID_PARAMETER, "Idempotency-Key must not be blank");
        }
        requireStorable(key, PAYMENT_KEY_LENGTH);
        return payments.createPayment(merchant, key, request);
    }
    public Page<PaymentResponse> listPayments(UUID merchant, PaymentStatus status, Pageable page) {
        access.merchant(merchant);
        return payments.listPayments(merchant, status, page);
    }
    public PaymentResponse getPayment(UUID merchant, UUID payment) {
        access.merchant(merchant);
        return payments.getPayment(merchant, payment);
    }
    public PaymentResponse capturePayment(UUID merchant, UUID payment, String key) {
        access.merchant(merchant);
        notFromIntegration(merchant, payment);
        return payments.capturePayment(merchant, payment, key);
    }
    public RefundResponse createRefund(UUID merchant, UUID payment, String key, CreateRefundRequest request) {
        access.merchant(merchant);
        notFromIntegration(merchant, payment);
        requireStorable(key, REFUND_KEY_LENGTH);
        return refunds.createRefund(merchant, payment, key, request);
    }
    public List<RefundResponse> getPaymentRefunds(UUID merchant, UUID payment) {
        access.merchant(merchant);
        return refunds.getPaymentRefunds(merchant, payment);
    }
    public MerchantBalanceResponse getMerchantBalance(UUID merchant) {
        access.merchant(merchant);
        return balances.getMerchantBalance(merchant);
    }
    private static void requireStorable(String key, int length) {
        if (key.length() > length) {
            throw new InvalidRequestException(ErrorCode.INVALID_PARAMETER, "Idempotency-Key must not be longer than " + length + " characters");
        }
    }
    /** The integration's own system decides about its payments, and it expects no other status than it caused. */
    private void notFromIntegration(UUID merchant, UUID payment) {
        String key = payments.getPayment(merchant, payment).getIdempotencyKey();
        if (key != null && key.startsWith(IntegrationPaymentStore.KEY_PREFIX)) {
            throw new ConflictException(ErrorCode.INTEGRATION_PAYMENT_READ_ONLY, "This payment belongs to the merchant's API integration and is read-only here");
        }
    }
}
