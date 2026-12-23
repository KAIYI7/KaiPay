package com.lky.kaipay.payout.service;

import com.lky.kaipay.common.api.BoundedPageRequest;
import com.lky.kaipay.common.exception.EntityNotFoundException;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.ledger.domain.JournalSourceType;
import com.lky.kaipay.payout.api.PayoutViews.PayoutItemView;
import com.lky.kaipay.payout.api.PayoutViews.PayoutView;
import com.lky.kaipay.payout.domain.PayoutStatus;
import com.lky.kaipay.security.ResourceAccess;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Read-only payout statements for the HTTP boundary. Payouts are created and settled only by the operator command. */
@Service
@Transactional(readOnly = true)
public class PayoutQueryService {

    private static final String PAYOUT_COLUMNS =
            "id, merchant_id, status, amount_cents, currency, item_count, cutoff, created_at, completed_at";

    private final ResourceAccess access;
    private final JdbcTemplate jdbc;

    public PayoutQueryService(ResourceAccess access, JdbcTemplate jdbc) {
        this.access = access;
        this.jdbc = jdbc;
    }

    /** Rejects any query parameter the route does not define, instead of ignoring it. */
    public static void parameters(Map<String, String> parameters, Set<String> allowed) {
        if (!allowed.containsAll(parameters.keySet())) {
            throw new InvalidRequestException(ErrorCode.UNSUPPORTED_QUERY_PARAMETER, "Unsupported payout query parameter");
        }
    }

    public Page<PayoutView> payouts(UUID merchantId, int page, int size, boolean admin) {
        authorize(merchantId, admin);
        Pageable pageable = page(page, size);
        Long total = jdbc.queryForObject("SELECT count(*) FROM payouts WHERE merchant_id = ?", Long.class, merchantId);
        // The cutoff is unique per merchant, so this order is total.
        var rows = jdbc.query("SELECT " + PAYOUT_COLUMNS + " FROM payouts WHERE merchant_id = ? "
                + "ORDER BY cutoff DESC LIMIT ? OFFSET ?", this::payout, merchantId, size, pageable.getOffset());
        return new PageImpl<>(rows, pageable, total == null ? 0 : total);
    }

    public PayoutView detail(UUID merchantId, UUID payoutId, boolean admin) {
        authorize(merchantId, admin);
        return find(merchantId, payoutId);
    }

    public Page<PayoutItemView> items(UUID merchantId, UUID payoutId, int page, int size, boolean admin) {
        authorize(merchantId, admin);
        Pageable pageable = page(page, size);
        PayoutView payout = find(merchantId, payoutId);
        // A payout's items never change after it is created, so the stored count is the total.
        // The CASE guards the cast: only a refund journal's source id is read as a refund id.
        var rows = jdbc.query("""
                SELECT i.journal_id, i.source_type, i.amount_cents, i.posted_at, j.source_id, r.payment_id AS refund_payment_id
                FROM payout_items i
                JOIN journals j ON j.id = i.journal_id
                LEFT JOIN refunds r ON r.merchant_id = i.merchant_id
                    AND r.id = CASE WHEN i.source_type = 'PAYMENT_REFUND' THEN j.source_id::uuid END
                WHERE i.payout_id = ? AND i.merchant_id = ?
                ORDER BY i.posted_at, i.journal_id LIMIT ? OFFSET ?
                """, (rs, row) -> item(rs, payout.currency()), payoutId, merchantId, size, pageable.getOffset());
        return new PageImpl<>(rows, pageable, payout.itemCount());
    }

    private void authorize(UUID merchantId, boolean admin) {
        if (!admin) {
            access.merchant(merchantId);
            return;
        }
        access.admin();
        if (merchantId == null) {
            throw new InvalidRequestException(ErrorCode.MERCHANT_REQUIRED, "An explicit merchant is required");
        }
    }

    private static Pageable page(int page, int size) {
        if (page > 100) {
            throw new InvalidRequestException(ErrorCode.PAGE_OUT_OF_RANGE, "Page must not exceed 100");
        }
        return BoundedPageRequest.of(page, size);
    }

    /** A foreign payout and a missing one give the same answer. */
    private PayoutView find(UUID merchantId, UUID payoutId) {
        return jdbc.query("SELECT " + PAYOUT_COLUMNS + " FROM payouts WHERE id = ? AND merchant_id = ?", this::payout,
                payoutId, merchantId).stream().findFirst()
                .orElseThrow(() -> new EntityNotFoundException(ErrorCode.PAYOUT_NOT_FOUND, "Payout not found"));
    }

    private PayoutView payout(ResultSet rs, int row) throws SQLException {
        return new PayoutView(rs.getObject("id", UUID.class), rs.getObject("merchant_id", UUID.class),
                PayoutStatus.valueOf(rs.getString("status")), rs.getLong("amount_cents"), rs.getString("currency"),
                rs.getInt("item_count"), instant(rs, "cutoff"), instant(rs, "created_at"), instant(rs, "completed_at"));
    }

    private static PayoutItemView item(ResultSet rs, String currency) throws SQLException {
        JournalSourceType type = JournalSourceType.valueOf(rs.getString("source_type"));
        UUID source = UUID.fromString(rs.getString("source_id"));
        return new PayoutItemView(rs.getObject("journal_id", UUID.class), type, rs.getLong("amount_cents"), currency,
                instant(rs, "posted_at"),
                type == JournalSourceType.PAYMENT_CAPTURE ? source : rs.getObject("refund_payment_id", UUID.class),
                type == JournalSourceType.PAYMENT_REFUND ? source : null,
                type == JournalSourceType.SETTLEMENT ? source : null);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
