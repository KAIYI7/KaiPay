package com.lky.kaipay.payment.service;

import com.lky.kaipay.common.observability.AfterCommit;
import com.lky.kaipay.common.observability.FailureDiagnostics;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.common.event.EventEnvelope;
import com.lky.kaipay.common.observability.CorrelationContext;
import com.lky.kaipay.common.exception.EntityNotFoundException;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.customer.domain.Customer;
import com.lky.kaipay.customer.repository.CustomerRepository;
import com.lky.kaipay.ledger.service.LedgerService;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.merchant.repository.MerchantRepository;
import com.lky.kaipay.outbox.domain.PaymentEventOutbox;
import com.lky.kaipay.outbox.domain.PaymentEventOutboxStatus;
import com.lky.kaipay.outbox.repository.PaymentEventOutboxRepository;
import com.lky.kaipay.payment.api.dto.CreatePaymentRequest;
import com.lky.kaipay.payment.api.dto.PaymentResponse;
import com.lky.kaipay.payment.domain.Payment;
import com.lky.kaipay.payment.domain.PaymentMethod;
import com.lky.kaipay.payment.domain.PaymentStatus;
import com.lky.kaipay.payment.domain.event.PaymentCapturedEvent;
import com.lky.kaipay.payment.domain.event.PaymentInitiatedEvent;
import com.lky.kaipay.payment.repository.PaymentMethodRepository;
import com.lky.kaipay.payment.repository.PaymentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentService {

    /** As JSON without spaces, in UTF-8. */
    private static final int MAX_METADATA_BYTES = 4096;
    /** The metadata itself is the first one. */
    private static final int MAX_METADATA_LEVELS = 10;

    private final PaymentRepository paymentRepository;
    private final MerchantRepository merchantRepository;
    private final CustomerRepository customerRepository;
    private final PaymentMethodRepository paymentMethodRepository;
    private final IdempotencyService idempotencyService;
    private final PaymentEventOutboxRepository paymentEventOutboxRepository;
    private final LedgerService ledgerService;
    private final ObjectMapper objectMapper;
    private final com.lky.kaipay.webhook.WebhookIntentService webhookIntents;

    /** Lists return the metadata of up to 100 payments, and an answer can't be written if it is nested too deep. */
    private boolean isSmall(Map<String, Object> metadata) {
        try {
            // Not writeValueAsBytes, which escapes an emoji and so counts 12 bytes instead of 4.
            return metadata == null || fits(metadata, MAX_METADATA_LEVELS)
                    && objectMapper.writeValueAsString(metadata).getBytes(StandardCharsets.UTF_8).length <= MAX_METADATA_BYTES;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize payment metadata", e);
        }
    }

    private static boolean fits(Object value, int levels) {
        Collection<?> inner = value instanceof Map<?, ?> object ? object.values() : value instanceof Collection<?> list ? list : null;
        return inner == null || levels > 0 && inner.stream().allMatch(item -> fits(item, levels - 1));
    }

    @Transactional
    public PaymentResponse createPayment(UUID merchantId, String idempotencyKey, CreatePaymentRequest request) {
        String requestHash = idempotencyService.computeRequestHash(request);

        // 1. Check if idempotent response already exists
        Optional<PaymentResponse> existingResponse = idempotencyService.getExistingResponse(merchantId, idempotencyKey, requestHash);
        if (existingResponse.isPresent()) {
            return existingResponse.get();
        }

        // Exact historical replays return retained evidence without creating new activity.
        com.lky.kaipay.common.MoneyCurrency.requireMyr(request.getCurrency());
        // A used key goes on to its usual 409: "too large" would hide that its payment exists.
        if (!isSmall(request.getMetadata())
                && paymentRepository.findByMerchantIdAndIdempotencyKey(merchantId, idempotencyKey).isEmpty()) {
            throw new InvalidRequestException(ErrorCode.VALIDATION_FAILED, "metadata may have at most " + MAX_METADATA_BYTES
                    + " bytes as JSON and at most " + MAX_METADATA_LEVELS + " levels");
        }

        // 2. Validate Merchant
        Merchant merchant = merchantRepository.findById(merchantId)
                .orElseThrow(() -> new EntityNotFoundException(ErrorCode.MERCHANT_NOT_FOUND, "Merchant not found with ID: " + merchantId));

        if (!merchant.isActive()) {
            throw new InvalidRequestException(ErrorCode.PAYMENT_MERCHANT_NOT_ACTIVE, "Merchant account is not active");
        }

        // 3. Validate Customer (Scoped to this Merchant)
        Customer customer = customerRepository.findByIdAndMerchantId(request.getCustomerId(), merchantId)
                .orElseThrow(() -> new EntityNotFoundException(
                        ErrorCode.CUSTOMER_NOT_FOUND, String.format("Customer %s not found for merchant %s", request.getCustomerId(), merchantId)
                ));

        // 4. Validate PaymentMethod if provided
        PaymentMethod paymentMethod = null;
        if (request.getPaymentMethodId() != null) {
            paymentMethod = paymentMethodRepository.findByIdAndCustomerId(request.getPaymentMethodId(), customer.getId())
                    .orElseThrow(() -> new EntityNotFoundException(
                            ErrorCode.PAYMENT_METHOD_NOT_FOUND, String.format("Payment method %s not found for customer %s", request.getPaymentMethodId(), customer.getId())
                    ));

            if (!paymentMethod.isActive()) {
                throw new InvalidRequestException(ErrorCode.PAYMENT_METHOD_NOT_ACTIVE, "Payment method is not active");
            }
        }

        // 5. Build and Save Payment Aggregate
        Payment payment = Payment.builder()
                .merchant(merchant)
                .customer(customer)
                .paymentMethod(paymentMethod)
                .amountCents(request.getAmountCents())
                .currency(request.getCurrency())
                .status(PaymentStatus.CREATED)
                .idempotencyKey(idempotencyKey)
                .metadata(request.getMetadata() != null ? new HashMap<>(request.getMetadata()) : new HashMap<>())
                .build();

        Payment savedPayment = paymentRepository.save(payment);
        AfterCommit.log(() -> log.info("Created payment {} with status CREATED for merchant {}", savedPayment.getId(), merchantId));

        // 6. Build and Save Transactional Outbox Record for PaymentInitiatedEvent
        PaymentInitiatedEvent initiatedEvent = PaymentInitiatedEvent.fromPayment(savedPayment);
        EventEnvelope<PaymentInitiatedEvent> envelope = EventEnvelope.of(
                "PaymentInitiatedEvent",
                "PAYMENT",
                savedPayment.getId().toString(),
                merchantId,
                initiatedEvent
        );

        String jsonPayload;
        try {
            jsonPayload = objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize outbox event envelope for payment {}: {}", savedPayment.getId(), FailureDiagnostics.summary(e));
            throw new IllegalStateException("Failed to serialize outbox event envelope", e);
        }

        PaymentEventOutbox outboxRecord = PaymentEventOutbox.builder()
                .aggregateType("PAYMENT")
                .aggregateId(savedPayment.getId().toString())
                .eventType("PaymentInitiatedEvent")
                .payload(jsonPayload)
                .headers(CorrelationContext.outboxHeaders(merchantId, envelope.getEventId()))
                .status(PaymentEventOutboxStatus.PENDING)
                .build();

        paymentEventOutboxRepository.save(outboxRecord);

        PaymentResponse response = PaymentResponse.fromDomain(savedPayment);

        // 7. Record response in idempotency cache
        idempotencyService.recordResponse(merchantId, idempotencyKey, requestHash, 201, response);

        return response;
    }

    @Transactional(readOnly = true)
    public PaymentResponse getPayment(UUID merchantId, UUID paymentId) {
        Payment payment = paymentRepository.findByIdAndMerchantId(paymentId, merchantId)
                .orElseThrow(() -> new EntityNotFoundException(
                        ErrorCode.PAYMENT_NOT_FOUND, String.format("Payment %s not found for merchant %s", paymentId, merchantId)
                ));
        return PaymentResponse.fromDomain(payment);
    }

    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<PaymentResponse> listPayments(
            UUID merchantId,
            PaymentStatus status,
            org.springframework.data.domain.Pageable pageable
    ) {
        if (!merchantRepository.existsById(merchantId)) {
            throw new EntityNotFoundException(ErrorCode.MERCHANT_NOT_FOUND, "Merchant not found with ID: " + merchantId);
        }

        org.springframework.data.domain.Page<Payment> page = (status != null)
                ? paymentRepository.findByMerchantIdAndStatus(merchantId, status, pageable)
                : paymentRepository.findByMerchantId(merchantId, pageable);

        return page.map(PaymentResponse::fromDomain);
    }

    @Transactional
    public PaymentResponse updateStatus(UUID merchantId, UUID paymentId, PaymentStatus targetStatus) {
        Payment payment = paymentRepository.findByIdAndMerchantId(paymentId, merchantId)
                .orElseThrow(() -> new EntityNotFoundException(
                        ErrorCode.PAYMENT_NOT_FOUND, String.format("Payment %s not found for merchant %s", paymentId, merchantId)
                ));

        payment.transitionTo(targetStatus);
        Payment updatedPayment = paymentRepository.save(payment);
        log.info("Transitioned payment {} to {}", paymentId, targetStatus);
        return PaymentResponse.fromDomain(updatedPayment);
    }

    @Transactional
    public PaymentResponse capturePayment(UUID merchantId, UUID paymentId, String idempotencyKey) {
        Payment payment = paymentRepository.findByIdAndMerchantId(paymentId, merchantId)
                .orElseThrow(() -> new EntityNotFoundException(
                        ErrorCode.PAYMENT_NOT_FOUND, String.format("Payment %s not found for merchant %s", paymentId, merchantId)
                ));

        if (payment.getStatus() == PaymentStatus.CAPTURED) {
            log.info("Payment {} is already CAPTURED, returning existing payment", paymentId);
            return PaymentResponse.fromEntity(payment);
        }

        if (payment.getStatus() != PaymentStatus.AUTHORIZED) {
            throw new InvalidRequestException(ErrorCode.PAYMENT_NOT_CAPTURABLE, "Cannot capture payment in status " + payment.getStatus());
        }

        com.lky.kaipay.common.MoneyCurrency.requireMyr(payment.getCurrency());
        payment.transitionTo(PaymentStatus.CAPTURED);
        Payment savedPayment = paymentRepository.save(payment);
        AfterCommit.log(() -> log.info("Captured payment {} for merchant {}", paymentId, merchantId));

        PaymentCapturedEvent capturedEvent = PaymentCapturedEvent.builder()
                .paymentId(savedPayment.getId())
                .merchantId(merchantId)
                .amountCents(savedPayment.getAmountCents())
                .currency(savedPayment.getCurrency())
                .capturedAt(Instant.now())
                .build();

        EventEnvelope<PaymentCapturedEvent> envelope = EventEnvelope.of(
                "PaymentCapturedEvent",
                "PAYMENT",
                savedPayment.getId().toString(),
                merchantId,
                capturedEvent
        );

        String jsonPayload;
        try {
            jsonPayload = objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize outbox event envelope for payment capture {}: {}", savedPayment.getId(), FailureDiagnostics.summary(e));
            throw new IllegalStateException("Failed to serialize outbox event envelope", e);
        }

        PaymentEventOutbox outboxRecord = PaymentEventOutbox.builder()
                .aggregateType("PAYMENT")
                .aggregateId(savedPayment.getId().toString())
                .eventType("PaymentCapturedEvent")
                .payload(jsonPayload)
                .headers(CorrelationContext.outboxHeaders(merchantId, envelope.getEventId()))
                .status(PaymentEventOutboxStatus.PENDING)
                .build();

        paymentEventOutboxRepository.save(outboxRecord);

        ledgerService.recordPaymentCapture(savedPayment, envelope.getEventId());
        webhookIntents.captured(savedPayment, envelope.getEventId(), envelope.getTimestamp());

        return PaymentResponse.fromEntity(savedPayment);
    }
}
