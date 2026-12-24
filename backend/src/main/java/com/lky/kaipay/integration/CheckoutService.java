package com.lky.kaipay.integration;

import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.integration.CheckoutStore.Checkout;
import com.lky.kaipay.payment.domain.PaymentStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Set;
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
    private final ReturnUrlOrigins returnOrigins;

    CheckoutService(CheckoutPage page, CheckoutStore checkouts, IntegrationPaymentStore store, IntegrationPaymentService payments,
                    ReturnUrlOrigins returnOrigins) {
        this.page = page;
        this.checkouts = checkouts;
        this.store = store;
        this.payments = payments;
        this.returnOrigins = returnOrigins;
    }

    /** For the merchant's server. Either a new link, or the payment that already exists. */
    public record Opened(UUID clientReference, long amountCents, String currency, String checkoutUrl, Instant expiresAt,
                         IntegrationPaymentService.Projection payment, boolean simulation) {
        @Override public String toString() { return "Opened[redacted]"; }
    }

    /**
     * What the payer may still do, or how the payment went. The payer's page has one text for each. UNCLEAR: there are
     * traces of a payment but not the payment, for example after an incomplete restore, so nobody may say it was not paid.
     */
    public enum State { READY, PROCESSING, APPROVED, DECLINED, FAILED, EXPIRED, CLOSED, AMOUNT_CHANGED, UNCLEAR }

    /**
     * For the payer. Everything here may be seen by whoever has the link, so the reference is only its first part.
     * changedAt is null without a payment. returnUrl is null without an approved return address. It is the only place
     * with the whole reference, which the merchant's page needs to find its order.
     */
    public record View(State state, String merchantName, long amountCents, String currency, String reference,
                       Instant expiresAt, long secondsLeft, Instant changedAt, String returnUrl, boolean simulation) {}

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
        if (before.state() != State.READY) return resultOf(before);
        try {
            var payment = payments.put(checkout.binding(), checkout.reference(), checkout.amount());
            return view(checkout, state(payment.status()), payment.updatedAt());
        } catch (IntegrationFailure failure) {
            if (!Set.of("FORBIDDEN", "IDEMPOTENCY_CONFLICT", "RECOVERY_REQUIRED").contains(failure.code)) throw failure;
        } catch (InvalidRequestException refused) {
            if (refused.code() != ErrorCode.PAYMENT_MERCHANT_NOT_ACTIVE) throw refused;
        }
        // Something changed since the check above. The refusal alone doesn't tell whether there is a payment: a merchant
        // suspended just after the payment was made is refused too.
        var after = view(checkout, store.read(checkout.binding(), checkout.reference()));
        if (after.state() == State.READY) throw new IntegrationFailure(503, "TEMPORARILY_UNAVAILABLE");
        return resultOf(after);
    }

    /** The payment's status, or the refusal if nothing can be paid. */
    private static View resultOf(View view) {
        return switch (view.state()) {
            case READY, PROCESSING, APPROVED, DECLINED, FAILED -> view;
            case EXPIRED, CLOSED, AMOUNT_CHANGED, UNCLEAR -> throw new IntegrationFailure(409, "CHECKOUT_" + view.state());
        };
    }

    private Checkout find(CheckoutToken token) {
        return checkouts.find(token).orElseThrow(() -> new IntegrationFailure(404, "CHECKOUT_NOT_FOUND"));
    }

    private View view(Checkout checkout, IntegrationPaymentStore.Snapshot payment) {
        if (payment.paymentId() != null) {
            // Never a result beside an amount that it does not belong to.
            if (!payment.amount().equals(checkout.amount())) return view(checkout, State.AMOUNT_CHANGED, null);
            return view(checkout, state(payment.status()), payment.updatedAt());
        }
        if (payment.cached()) {
            LOG.warn("Checkout needs operator recovery integrationId={}", checkout.binding().integrationId());
            return view(checkout, State.UNCLEAR, null);
        }
        if (checkout.secondsLeft() == 0) return view(checkout, State.EXPIRED, null);
        return view(checkout, payment.active() && checkout.keyed() ? State.READY : State.CLOSED, null);
    }

    private View view(Checkout checkout, State state, Instant changedAt) {
        return new View(state, checkout.merchantName(), checkout.amount(), "MYR", checkout.reference().toString().substring(0, 8),
                checkout.expiresAt(), checkout.secondsLeft(), changedAt, returnUrl(checkout), true);
    }

    /** Says nothing about the payment: anyone can open this address, so the merchant's server has to ask KaiPay. */
    private String returnUrl(Checkout checkout) {
        return returnOrigins.allows(checkout.returnUrl()) ? checkout.returnUrl() + "?reference=" + checkout.reference() : null;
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
