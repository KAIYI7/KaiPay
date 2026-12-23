package com.lky.kaipay.integration;

import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What the payer is told when something changes between the check and the payment, which HTTP can't time reliably. */
class CheckoutServiceUnitTest {
    private final CheckoutPage page = mock(CheckoutPage.class);
    private final CheckoutStore checkouts = mock(CheckoutStore.class);
    private final IntegrationPaymentStore store = mock(IntegrationPaymentStore.class);
    private final IntegrationPaymentService payments = mock(IntegrationPaymentService.class);
    private final CheckoutService service = new CheckoutService(page, checkouts, store, payments);
    private final CheckoutToken token = CheckoutToken.create();

    @BeforeEach void aLinkThatCanBePaid() {
        var binding = new IntegrationKeyStore.MerchantBinding(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var reference = UUID.randomUUID();
        when(checkouts.find(token)).thenReturn(Optional.of(
                new CheckoutStore.Checkout(binding, reference, 100, "Shop", true, Instant.now().plusSeconds(60), 60)));
        when(store.read(binding, reference)).thenReturn(
                new IntegrationPaymentStore.Snapshot(true, false, null, null, null, null, null, false, null, null, null));
        assertThat(service.view(token).state()).isEqualTo(CheckoutService.State.READY);
    }

    private void payFailsWith(RuntimeException failure) { when(payments.put(any(), any(), eq(100L))).thenThrow(failure); }

    @Test void aMerchantThatWasJustSuspendedIsClosed() {
        payFailsWith(new IntegrationFailure(403, "FORBIDDEN"));
        refused(409, "CHECKOUT_CLOSED");
    }
    @Test void alsoWhenThePaymentItselfFindsOut() {
        payFailsWith(new InvalidRequestException(ErrorCode.PAYMENT_MERCHANT_NOT_ACTIVE, "Merchant account is not active"));
        refused(409, "CHECKOUT_CLOSED");
    }
    @Test void anotherAmountThatWasFirstIsAChange() {
        payFailsWith(new IntegrationFailure(409, "IDEMPOTENCY_CONFLICT"));
        refused(409, "CHECKOUT_AMOUNT_CHANGED");
    }
    @Test void aReferenceThatNeedsAnOperatorIsClosed() {
        payFailsWith(new IntegrationFailure(409, "RECOVERY_REQUIRED"));
        refused(409, "CHECKOUT_CLOSED");
    }
    /** Nobody knows whether these created a payment, so the payer must not be told that nothing was paid. */
    @Test void anythingElseStaysUnknown() {
        payFailsWith(new IntegrationFailure(503, "TEMPORARILY_UNAVAILABLE"));
        refused(503, "TEMPORARILY_UNAVAILABLE");
        var service = new CheckoutService(page, checkouts, store, payments);
        for (RuntimeException failure : new RuntimeException[] {new IllegalStateException("broken"),
                new InvalidRequestException(ErrorCode.UNSUPPORTED_CURRENCY, "other refusal")}) {
            org.mockito.Mockito.reset(payments);
            when(payments.put(any(), any(), anyLong())).thenThrow(failure);
            assertThatThrownBy(() -> service.pay(token)).isSameAs(failure);
        }
    }

    private void refused(int status, String code) {
        assertThatThrownBy(() -> service.pay(token)).isInstanceOfSatisfying(IntegrationFailure.class, failure -> {
            assertThat(failure.status).isEqualTo(status);
            assertThat(failure.code).isEqualTo(code);
        });
    }
}
