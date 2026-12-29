package com.lky.kaipay.payment.domain;

import com.lky.kaipay.common.exception.InvalidStateTransitionException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;

import static com.lky.kaipay.payment.domain.PaymentStatus.AUTHORIZED;
import static com.lky.kaipay.payment.domain.PaymentStatus.CAPTURED;
import static com.lky.kaipay.payment.domain.PaymentStatus.DECLINED;
import static com.lky.kaipay.payment.domain.PaymentStatus.FAILED;
import static com.lky.kaipay.payment.domain.PaymentStatus.PARTIALLY_REFUNDED;
import static com.lky.kaipay.payment.domain.PaymentStatus.PROCESSING;
import static com.lky.kaipay.payment.domain.PaymentStatus.REFUNDED;
import static com.lky.kaipay.payment.domain.PaymentStatus.REFUND_PENDING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Payment State Machine Unit Tests")
class PaymentStateMachineUnitTest {

    /** The whole table, so that a move that is added by mistake is noticed too. */
    @ParameterizedTest
    @EnumSource(PaymentStatus.class)
    void aPaymentMovesOnlyAsListedHere(PaymentStatus from) {
        Set<PaymentStatus> next = switch (from) {
            case CREATED -> Set.of(PROCESSING, FAILED);
            case PROCESSING -> Set.of(AUTHORIZED, DECLINED, FAILED);
            case AUTHORIZED -> Set.of(CAPTURED, FAILED);
            case CAPTURED -> Set.of(REFUND_PENDING, PARTIALLY_REFUNDED, REFUNDED);
            case REFUND_PENDING -> Set.of(CAPTURED, REFUNDED);
            case PARTIALLY_REFUNDED -> Set.of(REFUNDED);
            case FAILED, DECLINED, REFUNDED -> Set.of();
        };
        Set<PaymentStatus> expected = EnumSet.of(from); // Staying is always allowed.
        expected.addAll(next);

        assertThat(Arrays.stream(PaymentStatus.values()).filter(from::canTransitionTo)).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(from.isTerminal()).isEqualTo(next.isEmpty());
    }

    @Nested
    @DisplayName("Payment Entity Transition Enforcement")
    class EntityTransitionEnforcement {

        @Test
        @DisplayName("Payment entity transition throws exception on illegal state transition")
        void paymentEntityThrowsOnIllegalTransition() {
            Payment payment = Payment.builder()
                    .amountCents(5000L)
                    .currency("MYR")
                    .status(PaymentStatus.CREATED)
                    .idempotencyKey("key-1")
                    .build();

            assertThatThrownBy(() -> payment.transitionTo(PaymentStatus.REFUNDED))
                    .isInstanceOf(InvalidStateTransitionException.class)
                    .hasMessageContaining("Invalid state transition from CREATED to REFUNDED");
        }

        @Test
        @DisplayName("Payment entity transitions successfully on legal paths")
        void paymentEntityTransitionsSuccessfully() {
            Payment payment = Payment.builder()
                    .amountCents(5000L)
                    .currency("MYR")
                    .status(PaymentStatus.CREATED)
                    .idempotencyKey("key-1")
                    .build();

            assertThatCode(() -> {
                payment.transitionTo(PaymentStatus.PROCESSING);
                payment.markAuthorized("gw-ref-123");
                payment.markCaptured();
                payment.markRefunded();
            }).doesNotThrowAnyException();

            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
            assertThat(payment.getGatewayReference()).isEqualTo("gw-ref-123");
        }
    }
}
