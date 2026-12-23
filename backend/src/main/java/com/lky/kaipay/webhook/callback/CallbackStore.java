package com.lky.kaipay.webhook.callback;

import com.lky.kaipay.common.exception.EntityNotFoundException;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.merchant.domain.MerchantStatus;
import com.lky.kaipay.webhook.delivery.PortalWebhookSecrets;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Callback requests and their endpoints. Every change happens in a transaction that holds the merchant's lock. */
@Repository
class CallbackStore {
    private static final String SELECT = """
            SELECT r.*, m.name AS merchant_name, requester.username AS requester, invitation.invited_by, inviter.username AS inviter,
                   decider.username AS decider, ender.username AS ender
              FROM merchant_webhook_requests r
              JOIN merchants m ON m.id = r.merchant_id
              JOIN demo_users requester ON requester.id = r.requested_by
              -- At most one row: an account comes from at most one invitation.
              LEFT JOIN merchant_user_invitations invitation ON invitation.user_id = r.requested_by
              LEFT JOIN demo_users inviter ON inviter.id = invitation.invited_by
              LEFT JOIN demo_users decider ON decider.id = r.decided_by
              LEFT JOIN demo_users ender ON ender.id = r.ended_by
            """;
    private final JdbcTemplate jdbc;

    CallbackStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    record Account(UUID userId, String username) {}

    /** invitedBy is null for a requester whose account an operator made. rotates is set for a new secret for an approved URL. */
    record Callback(UUID id, UUID merchantId, String merchantName, String url, CallbackState state, UUID rotates,
                    Account requestedBy, Account invitedBy, Instant requestedAt, Account decidedBy, Instant decidedAt,
                    UUID keyId, String secretRef, UUID endpointId, Account endedBy, Instant endedAt, CallbackReason reasonCode) {}

    /**
     * Serializes everything about one merchant's callback, also with status changes and operator enrollment. Payments
     * don't wait for it.
     */
    MerchantStatus lockMerchant(UUID merchantId) {
        return MerchantStatus.valueOf(jdbc.queryForObject("SELECT status FROM merchants WHERE id = ? FOR NO KEY UPDATE", String.class, merchantId));
    }

    Callback get(UUID id) {
        return find("r.id = ?", id).orElseThrow(() -> new EntityNotFoundException(ErrorCode.CALLBACK_NOT_FOUND, "Callback request not found"));
    }

    /** Waiting for a decision, or approved and not active yet. */
    Optional<Callback> open(UUID merchantId) { return find("r.merchant_id = ? AND r.state IN ('REQUESTED', 'APPROVED')", merchantId); }

    Optional<Callback> active(UUID merchantId) { return find("r.merchant_id = ? AND r.state = 'ACTIVATED'", merchantId); }

    Optional<Callback> latest(UUID merchantId) { return find("r.merchant_id = ? ORDER BY r.number DESC LIMIT 1", merchantId); }

    /** The last callback that was ever active, if it is in use or the merchant disabled it. Older ones are always REPLACED or REVOKED. */
    Optional<Callback> current(UUID merchantId) {
        return find("r.merchant_id = ? AND r.endpoint_id IS NOT NULL ORDER BY r.number DESC LIMIT 1", merchantId)
                .filter(last -> last.state() == CallbackState.ACTIVATED || last.state() == CallbackState.DISABLED);
    }

    /**
     * The callback whose address may get a new secret without another review: the current one, unless an administrator
     * revoked a new secret for it.
     */
    Optional<Callback> rotatable(UUID merchantId) {
        return current(merchantId).filter(last -> find("r.rotates = ? AND r.state = 'REVOKED' LIMIT 1", last.id()).isEmpty());
    }

    /** An operator enrolled this merchant's endpoint with the command. The portal never replaces it. */
    boolean operatorManaged(UUID merchantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM merchant_webhook_endpoints WHERE merchant_id = ? "
                + "AND state = 'ACTIVE' AND NOT starts_with(secret_ref, ?))", Boolean.class, merchantId, PortalWebhookSecrets.REFERENCE_PREFIX));
    }

    Callback insert(UUID merchantId, String url, UUID rotates, UUID user) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO merchant_webhook_requests (id, merchant_id, url, state, rotates, requested_by, requested_at)
                VALUES (?, ?, ?, ?, ?, ?, statement_timestamp())
                """, id, merchantId, url, (rotates == null ? CallbackState.REQUESTED : CallbackState.APPROVED).name(), rotates, user);
        return get(id);
    }

    void decide(Callback callback, CallbackState decision, UUID administrator, CallbackReason reason) {
        jdbc.update("UPDATE merchant_webhook_requests SET state = ?, decided_by = ?, decided_at = statement_timestamp(), reason_code = ? WHERE id = ?",
                decision.name(), administrator, reason == null ? null : reason.name(), callback.id());
    }

    void setKey(Callback callback, UUID keyId, String secretRef) {
        jdbc.update("UPDATE merchant_webhook_requests SET key_id = ?, secret_ref = ? WHERE id = ?", keyId, secretRef, callback.id());
    }

    /** From here on new payment events are recorded for this address. */
    void activate(Callback callback, String path, UUID user) {
        UUID endpoint = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO merchant_webhook_endpoints
                    (id, merchant_id, url, hostname, path, pins, key_id, secret_ref, state, created_by, reason_code)
                VALUES (?, ?, ?, '127.0.0.1', ?, ARRAY['127.0.0.1'], ?, ?, 'ACTIVE', ?, 'PORTAL_ACTIVATION')
                """, endpoint, callback.merchantId(), callback.url(), path, callback.keyId(), callback.secretRef(), user.toString());
        jdbc.update("UPDATE merchant_webhook_requests SET state = 'ACTIVATED', endpoint_id = ? WHERE id = ?", endpoint, callback.id());
    }

    /** Also retires the endpoint of an active callback, which cancels its unsent events. */
    void end(Callback callback, CallbackState end, UUID user, CallbackReason reason) {
        if (callback.state() == CallbackState.ACTIVATED) {
            jdbc.update("UPDATE merchant_webhook_endpoints SET state = 'RETIRED', retired_at = statement_timestamp(), retired_by = ?, "
                    + "retirement_reason_code = ? WHERE id = ? AND state = 'ACTIVE'", user.toString(), "PORTAL_" + end, callback.endpointId());
        }
        jdbc.update("UPDATE merchant_webhook_requests SET state = ?, ended_by = ?, ended_at = statement_timestamp(), reason_code = ? WHERE id = ?",
                end.name(), user, reason == null ? null : reason.name(), callback.id());
    }

    List<Callback> page(CallbackState state, int size, long offset) {
        // Those that wait for a decision first.
        return state == null ? list("TRUE ORDER BY (r.state = 'REQUESTED') DESC, r.number DESC LIMIT ? OFFSET ?", size, offset)
                : list("r.state = ? ORDER BY r.number DESC LIMIT ? OFFSET ?", state.name(), size, offset);
    }

    long count(CallbackState state) {
        Long count = state == null ? jdbc.queryForObject("SELECT count(*) FROM merchant_webhook_requests", Long.class)
                : jdbc.queryForObject("SELECT count(*) FROM merchant_webhook_requests WHERE state = ?", Long.class, state.name());
        return count == null ? 0 : count;
    }

    private Optional<Callback> find(String condition, Object value) { return list(condition, value).stream().findFirst(); }

    private List<Callback> list(String condition, Object... values) {
        return jdbc.query(SELECT + " WHERE " + condition, CallbackStore::callback, values);
    }

    private static Callback callback(ResultSet row, int index) throws SQLException {
        String reason = row.getString("reason_code");
        return new Callback(row.getObject("id", UUID.class), row.getObject("merchant_id", UUID.class), row.getString("merchant_name"),
                row.getString("url"), CallbackState.valueOf(row.getString("state")), row.getObject("rotates", UUID.class),
                account(row, "requested_by", "requester"), account(row, "invited_by", "inviter"), instant(row, "requested_at"),
                account(row, "decided_by", "decider"), instant(row, "decided_at"), row.getObject("key_id", UUID.class),
                row.getString("secret_ref"), row.getObject("endpoint_id", UUID.class), account(row, "ended_by", "ender"),
                instant(row, "ended_at"), reason == null ? null : CallbackReason.valueOf(reason));
    }

    private static Account account(ResultSet row, String id, String name) throws SQLException {
        UUID user = row.getObject(id, UUID.class);
        return user == null ? null : new Account(user, row.getString(name));
    }

    static Instant instant(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
