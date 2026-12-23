package com.lky.kaipay.common.observability;

import com.lky.kaipay.payment.domain.PaymentStatus;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/** How long customers wait for the asynchronous part of a payment. Records nothing unless metrics are exported. */
@Slf4j
@Component
public class AuthorizationMetrics {
    private final Map<PaymentStatus, Timer> durations;

    public AuthorizationMetrics(MeterRegistry registry) {
        durations = Map.of(PaymentStatus.AUTHORIZED, timer(registry, "authorized"),
                PaymentStatus.DECLINED, timer(registry, "declined"),
                PaymentStatus.FAILED, timer(registry, "failed"));
    }

    /** Never fails: the payment is already committed, and an error here would send its event to the dead letters. */
    public void completed(PaymentStatus outcome, Instant createdAt) {
        try {
            durations.get(outcome).record(Duration.between(createdAt, Instant.now()));
        } catch (RuntimeException failure) {
            log.warn("A payment was not timed: {}", FailureDiagnostics.summary(failure));
        }
    }

    private static Timer timer(MeterRegistry registry, String outcome) {
        return Timer.builder("kaipay.authorization.duration")
                .description("Time from creating a payment to its final authorization state")
                .tag("outcome", outcome).register(registry);
    }
}
