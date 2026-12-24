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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** What the payer is told when something changes between the check and the payment, which HTTP can't time reliably. */
class CheckoutServiceUnitTest {
    private final CheckoutPage page = mock(CheckoutPage.class);
    private final CheckoutStore checkouts = mock(CheckoutStore.class);
    private final IntegrationPaymentStore store = mock(IntegrationPaymentStore.class);
    private final IntegrationPaymentService payments = mock(IntegrationPaymentService.class);
    private final CheckoutService service = new CheckoutService(page, checkouts, store, payments, mock(ReturnUrlOrigins.class));
    private final CheckoutToken token = CheckoutToken.create();
    private final IntegrationKeyStore.MerchantBinding binding =
            new IntegrationKeyStore.MerchantBinding(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    private final UUID reference = UUID.randomUUID();

    @BeforeEach void aLinkThatCanBePaid() {
        when(checkouts.find(token)).thenReturn(Optional.of(
                new CheckoutStore.Checkout(binding, reference, 100, "Shop", true, Instant.now().plusSeconds(60), 60, null)));
        when(store.read(binding, reference)).thenReturn(without(true, false));
        assertThat(service.view(token).state()).isEqualTo(CheckoutService.State.READY);
    }

    private static IntegrationPaymentStore.Snapshot without(boolean active, boolean cached) {
        return new IntegrationPaymentStore.Snapshot(active, cached, null, null, null, null, null, false, null, null, null);
    }
    private static IntegrationPaymentStore.Snapshot with(boolean active, long amount) {
        return new IntegrationPaymentStore.Snapshot(active, true, UUID.randomUUID(), UUID.randomUUID(), amount, "MYR", null, true,
                "CREATED", 0L, Instant.now());
    }
    /** Pay is refused, and afterwards the database looks like this. */
    private void payFailsWith(RuntimeException failure, IntegrationPaymentStore.Snapshot after) {
        reset(payments);
        when(payments.put(any(), any(), eq(100L))).thenThrow(failure);
        when(store.read(binding, reference)).thenReturn(without(true, false), after);
    }

    @Test void aMerchantThatWasJustSuspendedIsClosed() {
        payFailsWith(new IntegrationFailure(403, "FORBIDDEN"), without(false, false));
        refused(409, "CHECKOUT_CLOSED");
    }
    @Test void alsoWhenThePaymentItselfFindsOut() {
        payFailsWith(new InvalidRequestException(ErrorCode.PAYMENT_MERCHANT_NOT_ACTIVE, "Merchant account is not active"), without(false, false));
        refused(409, "CHECKOUT_CLOSED");
    }
    /** The payment is made first and read again after, and an administrator can suspend the merchant in between. */
    @Test void aPaymentMadeJustBeforeTheSuspensionIsShown() {
        for (RuntimeException failure : new RuntimeException[] {new IntegrationFailure(403, "FORBIDDEN"),
                new InvalidRequestException(ErrorCode.PAYMENT_MERCHANT_NOT_ACTIVE, "Merchant account is not active")}) {
            payFailsWith(failure, with(false, 100));
            assertThat(service.pay(token).state()).isEqualTo(CheckoutService.State.PROCESSING);
            payFailsWith(failure, with(false, 200));
            refused(409, "CHECKOUT_AMOUNT_CHANGED");
        }
    }
    @Test void anotherAmountThatWasFirstIsAChange() {
        payFailsWith(new IntegrationFailure(409, "IDEMPOTENCY_CONFLICT"), with(true, 200));
        refused(409, "CHECKOUT_AMOUNT_CHANGED");
    }
    /** A trace of a payment without the payment. The payer must not be told that nothing was paid, before or after Pay. */
    @Test void aReferenceThatNeedsAnOperatorIsUnclear() {
        payFailsWith(new IntegrationFailure(409, "RECOVERY_REQUIRED"), without(true, true));
        refused(409, "CHECKOUT_UNCLEAR");
        assertThat(service.view(token).state()).isEqualTo(CheckoutService.State.UNCLEAR);
        refused(409, "CHECKOUT_UNCLEAR");
        when(store.read(binding, reference)).thenReturn(without(false, true));
        assertThat(service.view(token).state()).isEqualTo(CheckoutService.State.UNCLEAR);
    }
    @Test void aRefusalThatNothingExplainsStaysUnknown() {
        payFailsWith(new IntegrationFailure(403, "FORBIDDEN"), without(true, false));
        refused(503, "TEMPORARILY_UNAVAILABLE");
    }
    @Test void withoutAPageTheMerchantsServerGetsNoLink() {
        assertThatThrownBy(() -> service.open(binding, reference, 100)).hasMessage("CHECKOUT_UNAVAILABLE");
        verifyNoInteractions(payments);
        verify(checkouts, never()).open(any(), any(), anyLong(), any());
    }
    /** Nobody knows whether these created a payment, so the payer must not be told that nothing was paid. */
    @Test void anythingElseStaysUnknown() {
        payFailsWith(new IntegrationFailure(503, "TEMPORARILY_UNAVAILABLE"), without(true, false));
        refused(503, "TEMPORARILY_UNAVAILABLE");
        for (RuntimeException failure : new RuntimeException[] {new IllegalStateException("broken"),
                new InvalidRequestException(ErrorCode.UNSUPPORTED_CURRENCY, "other refusal")}) {
            payFailsWith(failure, without(true, false));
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
