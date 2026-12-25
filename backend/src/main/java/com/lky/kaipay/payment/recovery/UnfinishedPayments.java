package com.lky.kaipay.payment.recovery;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Payments without a final state, the oldest first, and what {@link PaymentRecovery} will do about each. Only a defect
 * could leave two events for one payment. The newest one is shown then.
 */
@Component
public class UnfinishedPayments {
    /** What happens next if the payment stays unfinished. */
    public enum Next {
        /** Its event waits to be sent to Kafka. */
        IN_OUTBOX,
        /** Its event is sent again at the time beside it, or later if more are due than one round takes. */
        SEND_AGAIN,
        /** Nothing: the provider was asked at least three times and never answered. */
        NO_ANSWER,
        /** Nothing: there is no answer, and it is older than 24 hours, or will be when its next turn comes. */
        TOO_OLD,
        /** Nothing: the event was sent again as often as allowed. */
        USED_UP,
        /** Nothing: sending again is switched off. */
        SWITCHED_OFF,
        /** Nothing: a record from before the durable simulator, or records that contradict each other. */
        UNCLEAR_RECORD,
        /** Nothing: the event is missing or incomplete, or was given up before Kafka. */
        NO_EVENT
    }

    /** No amount and no customer: this is only for finding out what is stuck. */
    public record UnfinishedPayment(UUID paymentId, UUID merchantId, String status, Instant createdAt, String answer, int timesAsked,
                                    int timesSentAgain, Instant sentAgainAt, Next next, Instant nextAt) {}

    /** The same rules as in {@link PaymentRecovery#SEND_AGAIN}. A test compares the two for every combination. */
    private static final String LIST = """
            SELECT p.id, p.merchant_id, p.status, p.created_at, COALESCE(a.disposition, 'NONE') AS answer,
                   COALESCE(a.evaluation_count, 0) AS asked, r.sent, r.last_at, w.due,
                   CASE WHEN o.status = 'PENDING' THEN 'IN_OUTBOX'
                        WHEN o.id IS NULL OR o.status <> 'PUBLISHED' OR o.published_at IS NULL THEN 'NO_EVENT'
                        WHEN (p.status = 'CREATED') <> (a.payment_id IS NULL) OR u.unanswered AND p.currency <> 'MYR' THEN 'UNCLEAR_RECORD'
                        WHEN u.unanswered AND a.evaluation_count >= 3 THEN 'NO_ANSWER'
                        WHEN u.unanswered AND now() >= p.created_at + interval '24 hours' THEN 'TOO_OLD'
                        WHEN m.resends = 0 THEN 'SWITCHED_OFF'
                        WHEN r.sent >= m.resends THEN 'USED_UP'
                        WHEN u.unanswered AND w.due >= p.created_at + interval '24 hours' THEN 'TOO_OLD'
                        ELSE 'SEND_AGAIN' END AS next
              FROM (SELECT id, merchant_id, status, currency, created_at FROM payments
                     WHERE status IN ('CREATED', 'PROCESSING') ORDER BY created_at, id LIMIT ? OFFSET ?) p
              LEFT JOIN simulated_authorization_operations a ON a.payment_id = p.id
              LEFT JOIN LATERAL (SELECT e.id, e.status, e.published_at FROM payment_events_outbox e
                                  WHERE e.aggregate_type = 'PAYMENT' AND e.aggregate_id = p.id::text AND e.event_type = 'PaymentInitiatedEvent'
                                  ORDER BY e.created_at DESC, e.id LIMIT 1) o ON true
             CROSS JOIN LATERAL (SELECT COALESCE(max(s.number), 0) AS sent, max(s.created_at) AS last_at
                                   FROM payment_event_resends s WHERE s.outbox_id = o.id) r
             CROSS JOIN LATERAL (SELECT o.published_at + interval '10 minutes' * power(6, LEAST(r.sent, 2)) AS due) w
             CROSS JOIN LATERAL (SELECT COALESCE(a.disposition, 'UNRESOLVED') = 'UNRESOLVED' AS unanswered) u
             CROSS JOIN (SELECT ?::int AS resends) m
             ORDER BY p.created_at, p.id
            """;

    private final JdbcTemplate jdbc;
    private final int maxResends;

    public UnfinishedPayments(JdbcTemplate jdbc, @Value("${kaipay.recovery.max-resends}") int maxResends) {
        this.jdbc = jdbc;
        this.maxResends = maxResends;
    }

    /** One snapshot, so that the total fits the rows. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<UnfinishedPayment> list(Pageable page) {
        var content = jdbc.query(LIST, UnfinishedPayments::read, page.getPageSize(), page.getOffset(), maxResends);
        Long total = jdbc.queryForObject("SELECT count(*) FROM payments WHERE status IN ('CREATED', 'PROCESSING')", Long.class);
        return new PageImpl<>(content, page, total == null ? 0 : total);
    }

    private static UnfinishedPayment read(ResultSet row, int index) throws SQLException {
        Next next = Next.valueOf(row.getString("next"));
        return new UnfinishedPayment(row.getObject("id", UUID.class), row.getObject("merchant_id", UUID.class), row.getString("status"),
                time(row, "created_at"), row.getString("answer"), row.getInt("asked"), row.getInt("sent"),
                time(row, "last_at"), next, next == Next.SEND_AGAIN ? time(row, "due") : null);
    }

    private static Instant time(ResultSet row, String column) throws SQLException {
        OffsetDateTime time = row.getObject(column, OffsetDateTime.class);
        return time == null ? null : time.toInstant();
    }
}
