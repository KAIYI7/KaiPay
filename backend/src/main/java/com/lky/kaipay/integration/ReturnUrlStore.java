package com.lky.kaipay.integration;

import com.lky.kaipay.common.exception.EntityNotFoundException;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.integration.MerchantIntegrationService.Account;
import com.lky.kaipay.merchant.domain.MerchantStatus;
import com.lky.kaipay.webhook.callback.CallbackReason;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Return addresses. Every change happens in a transaction that holds the merchant's lock. */
@Repository
class ReturnUrlStore {
    private static final String SELECT = """
            SELECT r.*, m.name AS merchant_name, requester.username AS requester, invitation.invited_by, inviter.username AS inviter,
                   decider.username AS decider, ender.username AS ender
              FROM merchant_return_urls r
              JOIN merchants m ON m.id = r.merchant_id
              JOIN demo_users requester ON requester.id = r.requested_by
              -- At most one row: an account comes from at most one invitation.
              LEFT JOIN merchant_user_invitations invitation ON invitation.user_id = r.requested_by
              LEFT JOIN demo_users inviter ON inviter.id = invitation.invited_by
              LEFT JOIN demo_users decider ON decider.id = r.decided_by
              LEFT JOIN demo_users ender ON ender.id = r.ended_by
            """;
    private final JdbcTemplate jdbc;

    ReturnUrlStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** invitedBy is null for a requester whose account an operator made. */
    record ReturnUrl(UUID id, UUID merchantId, String merchantName, String url, ReturnUrlState state, Account requestedBy, Account invitedBy,
                     Instant requestedAt, Account decidedBy, Instant decidedAt, Account endedBy, Instant endedAt, CallbackReason reasonCode) {}

    /** The same lock as for callbacks and status changes. Payments and payers don't wait for it. */
    MerchantStatus lockMerchant(UUID merchantId) {
        return MerchantStatus.valueOf(jdbc.queryForObject("SELECT status FROM merchants WHERE id = ? FOR NO KEY UPDATE", String.class, merchantId));
    }

    ReturnUrl get(UUID id) {
        return find("r.id = ?", id).orElseThrow(() -> new EntityNotFoundException(ErrorCode.RETURN_URL_NOT_FOUND, "Return address not found"));
    }

    Optional<ReturnUrl> open(UUID merchantId) { return find("r.merchant_id = ? AND r.state = 'REQUESTED'", merchantId); }

    Optional<ReturnUrl> approved(UUID merchantId) { return find("r.merchant_id = ? AND r.state = 'APPROVED'", merchantId); }

    /** The last rejection or revocation, unless something was requested or approved after it. */
    Optional<ReturnUrl> refused(UUID merchantId) {
        return find("""
                r.merchant_id = ? AND r.state IN ('REJECTED', 'REVOKED') AND NOT EXISTS (SELECT 1 FROM merchant_return_urls later
                    WHERE later.merchant_id = r.merchant_id AND later.id <> r.id
                      AND greatest(later.requested_at, later.decided_at, CASE later.state WHEN 'REVOKED' THEN later.ended_at END)
                          > coalesce(r.ended_at, r.decided_at))
                ORDER BY r.number DESC LIMIT 1""", merchantId);
    }

    ReturnUrl insert(UUID merchantId, String url, UUID user) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO merchant_return_urls (id, merchant_id, url, state, requested_by, requested_at) "
                + "VALUES (?, ?, ?, 'REQUESTED', ?, statement_timestamp())", id, merchantId, url, user);
        return get(id);
    }

    void decide(ReturnUrl address, ReturnUrlState decision, UUID administrator, CallbackReason reason) {
        jdbc.update("UPDATE merchant_return_urls SET state = ?, decided_by = ?, decided_at = statement_timestamp(), reason_code = ? WHERE id = ?",
                decision.name(), administrator, reason == null ? null : reason.name(), address.id());
    }

    void end(ReturnUrl address, ReturnUrlState end, UUID user, CallbackReason reason) {
        jdbc.update("UPDATE merchant_return_urls SET state = ?, ended_by = ?, ended_at = statement_timestamp(), reason_code = ? WHERE id = ?",
                end.name(), user, reason == null ? null : reason.name(), address.id());
    }

    List<ReturnUrl> page(ReturnUrlState state, int size, long offset) {
        // Those that wait for a decision first.
        return state == null ? list("TRUE ORDER BY (r.state = 'REQUESTED') DESC, r.number DESC LIMIT ? OFFSET ?", size, offset)
                : list("r.state = ? ORDER BY r.number DESC LIMIT ? OFFSET ?", state.name(), size, offset);
    }

    long count(ReturnUrlState state) {
        Long count = state == null ? jdbc.queryForObject("SELECT count(*) FROM merchant_return_urls", Long.class)
                : jdbc.queryForObject("SELECT count(*) FROM merchant_return_urls WHERE state = ?", Long.class, state.name());
        return count == null ? 0 : count;
    }

    private Optional<ReturnUrl> find(String condition, Object value) { return list(condition, value).stream().findFirst(); }

    private List<ReturnUrl> list(String condition, Object... values) {
        return jdbc.query(SELECT + " WHERE " + condition, ReturnUrlStore::address, values);
    }

    private static ReturnUrl address(ResultSet row, int index) throws SQLException {
        String reason = row.getString("reason_code");
        return new ReturnUrl(row.getObject("id", UUID.class), row.getObject("merchant_id", UUID.class), row.getString("merchant_name"),
                row.getString("url"), ReturnUrlState.valueOf(row.getString("state")), account(row, "requested_by", "requester"),
                account(row, "invited_by", "inviter"), instant(row, "requested_at"), account(row, "decided_by", "decider"),
                instant(row, "decided_at"), account(row, "ended_by", "ender"), instant(row, "ended_at"),
                reason == null ? null : CallbackReason.valueOf(reason));
    }

    private static Account account(ResultSet row, String id, String name) throws SQLException {
        UUID user = row.getObject(id, UUID.class);
        return user == null ? null : new Account(user, row.getString(name));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
