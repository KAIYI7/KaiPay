package com.lky.kaipay.integration;

import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.integration.CheckoutStore.Checkout;
import com.lky.kaipay.payment.domain.PaymentStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.UUID;

/**
 * A payer opens a merchant's link and presses Pay. Only then does a payment exist, made exactly as if the merchant's
 * server had sent the PUT for it. So there is one payment per reference, whoever is first and however often.
 *
 * <p>No surrounding transaction: {@link IntegrationPaymentService#put} reads again after a lost race, which a broken
 * transaction would not allow.
 */
@Service
public class CheckoutService {
    private static final Logger LOG = LoggerFactory.getLogger(CheckoutService.class);
    private final CheckoutPage page;
    private final CheckoutStore checkouts;
    private final IntegrationPaymentStore store;
    private final IntegrationPaymentService payments;

    public CheckoutService(CheckoutPage page, CheckoutStore checkouts, IntegrationPaymentStore store, IntegrationPaymentService payments) {
        this.page = page;
        this.checkouts = checkouts;
        this.store = store;
        this.payments = payments;
    }

    /** For the merchant's server. Either a new link, or the payment that already exists. */
    public record Opened(UUID clientReference, long amountCents, String currency, String checkoutUrl, Instant expiresAt,
                         IntegrationPaymentService.Projection payment, boolean simulation) {
        @Override public String toString() { return "Opened[redacted]"; }
    }

    /** What the payer may still do, or how the payment went. The payer's page has one text for each. */
    public enum State { READY, PROCESSING, APPROVED, DECLINED, FAILED, EXPIRED, CLOSED, AMOUNT_CHANGED }

    /**
     * For the payer. Everything here may be seen by whoever has the link, so the reference is only its first part.
     * changedAt is null without a payment.
     */
    public record View(State state, String merchantName, long amountCents, String currency, String reference,
                       Instant expiresAt, long secondsLeft, Instant changedAt, boolean simulation) {}

    public Opened open(IntegrationBinding binding, UUID reference, long amount) {
        if (!page.enabled() || !binding.merchantManaged()) throw new IntegrationFailure(404, "CHECKOUT_UNAVAILABLE");
        var payment = payments.find(binding, reference, amount);
        if (payment.isPresent()) return new Opened(reference, amount, "MYR", null, null, payment.get(), true);
        var token = CheckoutToken.create();
        var expiresAt = checkouts.open(binding, reference, amount, token)
                .orElseThrow(() -> new IntegrationFailure(409, "IDEMPOTENCY_CONFLICT"));
        return new Opened(reference, amount, "MYR", page.link(token), expiresAt, null, true);
    }

    public View view(CheckoutToken token) {
        var checkout = find(token);
        return view(checkout, store.read(checkout.binding(), checkout.reference()));
    }

    /** Creates the payment, or returns the one that exists, however the link and the merchant changed since. */
    public View pay(CheckoutToken token) {
        var checkout = find(token);
        var before = view(checkout, store.read(checkout.binding(), checkout.reference()));
        switch (before.state()) {
            case READY -> { }
            case EXPIRED -> throw new IntegrationFailure(409, "CHECKOUT_EXPIRED");
            case CLOSED -> throw new IntegrationFailure(409, "CHECKOUT_CLOSED");
            case AMOUNT_CHANGED -> throw new IntegrationFailure(409, "CHECKOUT_AMOUNT_CHANGED");
            default -> { return before; }
        }
        try {
            var payment = payments.put(checkout.binding(), checkout.reference(), checkout.amount());
            return view(checkout, state(payment.status()), payment.updatedAt());
        } catch (IntegrationFailure failure) {
            throw switch (failure.code) {
                case "FORBIDDEN" -> new IntegrationFailure(409, "CHECKOUT_CLOSED");
                case "IDEMPOTENCY_CONFLICT" -> new IntegrationFailure(409, "CHECKOUT_AMOUNT_CHANGED");
                case "RECOVERY_REQUIRED" -> {
                    LOG.warn("Checkout needs operator recovery integrationId={}", checkout.binding().integrationId());
                    yield new IntegrationFailure(409, "CHECKOUT_CLOSED");
                }
                default -> failure;
            };
        } catch (InvalidRequestException refused) {
            // Suspended between the check above and the payment.
            if (refused.code() == ErrorCode.PAYMENT_MERCHANT_NOT_ACTIVE) throw new IntegrationFailure(409, "CHECKOUT_CLOSED");
            throw refused;
        }
    }

    private Checkout find(CheckoutToken token) {
        return checkouts.find(token).orElseThrow(() -> new IntegrationFailure(404, "CHECKOUT_NOT_FOUND"));
    }

    private static View view(Checkout checkout, IntegrationPaymentStore.Snapshot payment) {
        if (payment.paymentId() != null) {
            // Never a result beside an amount that it does not belong to.
            if (!payment.amount().equals(checkout.amount())) return view(checkout, State.AMOUNT_CHANGED, null);
            return view(checkout, state(payment.status()), payment.updatedAt());
        }
        if (checkout.secondsLeft() == 0) return view(checkout, State.EXPIRED, null);
        return view(checkout, payment.active() && checkout.keyed() ? State.READY : State.CLOSED, null);
    }

    private static View view(Checkout checkout, State state, Instant changedAt) {
        return new View(state, checkout.merchantName(), checkout.amount(), "MYR", checkout.reference().toString().substring(0, 8),
                checkout.expiresAt(), checkout.secondsLeft(), changedAt, true);
    }

    private static State state(String status) {
        return switch (PaymentStatus.valueOf(status)) {
            case CREATED, PROCESSING -> State.PROCESSING;
            case DECLINED -> State.DECLINED;
            case FAILED -> State.FAILED;
            case AUTHORIZED, CAPTURED, REFUND_PENDING, PARTIALLY_REFUNDED, REFUNDED -> State.APPROVED;
        };
    }
}
