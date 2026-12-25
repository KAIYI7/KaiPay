package com.lky.kaipay.payment.recovery;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Finds payments that are still unfinished long after their event was sent, usually because an outage used up all
 * attempts, and sends their original event again. It changes no payment itself: it puts the event back into the outbox,
 * and the publisher and the consumer do what they always do.
 */
@Slf4j
@Component
public class PaymentRecovery {
    /**
     * One statement, so the note and the change of the outbox are saved together or not at all. It locks only outbox rows,
     * passes by those that are locked, and so never waits. If another instance was faster, PostgreSQL checks the changed
     * row again: it is no longer PUBLISHED, or was published just now.
     * <p>
     * An answer that the provider has given is applied at any age. Without one, KaiPay asks again only within 24 hours,
     * and only a provider that was asked fewer than three times: after that, silence is its answer (RM7,777.00).
     */
    static final String SEND_AGAIN = """
            WITH due AS (
                SELECT o.id AS outbox_id, p.id AS payment_id, p.status, COALESCE(a.disposition, 'NONE') AS answer,
                       o.published_at, r.sent + 1 AS number
                  FROM payments p
                  JOIN payment_events_outbox o ON o.aggregate_type = 'PAYMENT' AND o.aggregate_id = p.id::text
                                              AND o.event_type = 'PaymentInitiatedEvent'
                  LEFT JOIN simulated_authorization_operations a ON a.payment_id = p.id
                 CROSS JOIN LATERAL (SELECT COALESCE(max(s.number), 0) AS sent FROM payment_event_resends s WHERE s.outbox_id = o.id) r
                 WHERE p.status IN ('CREATED', 'PROCESSING') AND o.status = 'PUBLISHED'
                   AND r.sent < ?
                   -- 10 minutes, 1 hour, then 6 hours: longer than three attempts can take
                   AND o.published_at < now() - interval '10 minutes' * power(6, LEAST(r.sent, 2))
                   AND (p.status = 'PROCESSING' AND a.disposition <> 'UNRESOLVED'
                        OR p.currency = 'MYR' AND p.created_at > now() - interval '24 hours'
                           AND (p.status = 'CREATED' AND a.payment_id IS NULL
                                OR p.status = 'PROCESSING' AND a.disposition = 'UNRESOLVED' AND a.evaluation_count < 3))
                 ORDER BY r.sent, p.created_at, o.id
                 LIMIT 20
                   FOR UPDATE OF o SKIP LOCKED
            ), noted AS (
                INSERT INTO payment_event_resends (outbox_id, number, payment_id, payment_status, answer, previous_published_at)
                SELECT outbox_id, number, payment_id, status, answer, published_at FROM due
            )
            UPDATE payment_events_outbox o SET status = 'PENDING', next_attempt_at = now()
              FROM due WHERE o.id = due.outbox_id
            RETURNING due.payment_id, due.number, due.status, due.answer
            """;

    private record Resend(UUID payment, int number, String status, String answer) {}

    private final JdbcTemplate jdbc;
    private final int maxResends;

    public PaymentRecovery(JdbcTemplate jdbc, @Value("${kaipay.recovery.max-resends}") int maxResends) {
        if (maxResends < 0) throw new IllegalArgumentException("kaipay.recovery.max-resends must be 0 (off) or more");
        this.jdbc = jdbc;
        this.maxResends = maxResends;
    }

    /** Returns how many events are on their way again. The first round waits, so that events still in Kafka go first. */
    @Scheduled(scheduler = "recoveryScheduler", initialDelay = 1, fixedDelay = 1, timeUnit = TimeUnit.MINUTES)
    public int sendAgain() {
        if (maxResends == 0) return 0;
        List<Resend> resends = jdbc.query(SEND_AGAIN, (row, index) -> new Resend(row.getObject("payment_id", UUID.class),
                row.getInt("number"), row.getString("status"), row.getString("answer")), maxResends);
        for (Resend resend : resends) {
            log.warn("Payment {} is still unfinished (status={}, answer={}). Its event is sent again: time {} of {}",
                    resend.payment(), resend.status(), resend.answer(), resend.number(), maxResends);
        }
        return resends.size();
    }
}
