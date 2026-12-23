package com.lky.kaipay.integration;

import com.lky.kaipay.common.exception.ConflictException;
import com.lky.kaipay.common.exception.EntityNotFoundException;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.merchant.service.MerchantLifecycleService;
import com.lky.kaipay.security.ResourceAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * A merchant user creates and revokes the API keys of their merchant. A key can only create and read simulated
 * authorizations for that merchant, so no administrator approves it.
 *
 * <p>The credential is returned once, by {@link #createKey}. Only its SHA-256 is stored, and it is never logged.
 */
@Service
public class MerchantIntegrationService {
    /** Two, so a new key can be tried before the old one is revoked. */
    static final int MAX_ACTIVE_KEYS = 2;
    private static final int LISTED_KEYS = 20;
    private static final Logger LOG = LoggerFactory.getLogger(MerchantIntegrationService.class);

    private final ResourceAccess access;
    private final IntegrationProperties properties;
    private final MerchantLifecycleService merchants;
    private final JdbcTemplate jdbc;
    private final SecureRandom random = new SecureRandom();

    public MerchantIntegrationService(ResourceAccess access, IntegrationProperties properties,
                                      MerchantLifecycleService merchants, JdbcTemplate jdbc) {
        this.access = access;
        this.properties = properties;
        this.merchants = merchants;
        this.jdbc = jdbc;
    }

    public record Account(UUID userId, String username) {}

    /** revokedBy is null for a key that an operator revoked. */
    public record Key(String keyId, Account createdBy, Instant createdAt, Instant revokedAt, Account revokedBy) {}

    /**
     * enabled says whether this installation accepts portal keys at all; operatorManaged, whether an operator has
     * configured this merchant's integration. integrationId is null until the first key is made.
     */
    public record Integration(boolean enabled, boolean operatorManaged, UUID merchantId, UUID integrationId, List<Key> keys) {}

    /** The only answer that ever carries the credential. */
    public record CreatedKey(UUID integrationId, Key key, String credential) {
        @Override public String toString() { return "CreatedKey[redacted]"; }
    }

    /** Active keys first, then the latest revoked ones. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Integration integration(UUID merchantId) {
        access.merchant(merchantId);
        UUID integration = jdbc.queryForList("SELECT id FROM merchant_integrations WHERE merchant_id = ?", UUID.class, merchantId)
                .stream().findFirst().orElse(null);
        List<Key> keys = integration == null ? List.of() : keys("""
                k.integration_id = ? ORDER BY (k.revoked_at IS NULL) DESC, k.created_at DESC, k.key_id LIMIT\s"""
                + LISTED_KEYS, integration);
        return new Integration(properties.merchantManaged(), operatorManaged(merchantId), merchantId, integration, keys);
    }

    // READ COMMITTED: what the other request committed must be visible after waiting for its lock.
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CreatedKey createKey(UUID merchantId) {
        access.merchant(merchantId);
        UUID user = access.principal().id();
        if (!properties.merchantManaged()) {
            throw new ConflictException(ErrorCode.API_KEYS_SWITCHED_OFF, "API keys are switched off in this KaiPay installation");
        }
        if (operatorManaged(merchantId)) {
            throw new ConflictException(ErrorCode.INTEGRATION_OPERATOR_MANAGED, "An operator manages this merchant's integration");
        }
        // Waits for a suspension or an operator's revocation in progress, and makes those wait for this key.
        if (!"ACTIVE".equals(jdbc.queryForObject("SELECT status FROM merchants WHERE id = ? FOR SHARE", String.class, merchantId))) {
            throw new ConflictException(ErrorCode.MERCHANT_NOT_ACTIVE, "The merchant is not active");
        }
        UUID customer = merchants.find(merchantId).map(MerchantLifecycleService.MerchantRef::customerId)
                .orElseThrow(() -> new ConflictException(ErrorCode.MERCHANT_HAS_NO_DEFAULT_CUSTOMER, "This merchant was not made by onboarding or the operator command and has no default customer, so it can't have API keys"));
        jdbc.update("""
                INSERT INTO merchant_integrations (id, merchant_id, customer_id, created_by, created_at)
                VALUES (?, ?, ?, ?, statement_timestamp()) ON CONFLICT (merchant_id) DO NOTHING
                """, UUID.randomUUID(), merchantId, customer, user);
        // The lock keeps two requests from both counting one active key.
        UUID integration = jdbc.queryForObject("SELECT id FROM merchant_integrations WHERE merchant_id = ? FOR UPDATE",
                UUID.class, merchantId);
        Integer active = jdbc.queryForObject("SELECT count(*) FROM merchant_integration_keys WHERE integration_id = ? "
                + "AND revoked_at IS NULL", Integer.class, integration);
        if (active == null || active >= MAX_ACTIVE_KEYS) {
            throw new ConflictException(ErrorCode.TOO_MANY_API_KEYS, "There are already " + MAX_ACTIVE_KEYS + " active keys. Revoke one first");
        }
        byte[] id = new byte[8];
        byte[] secret = new byte[32];
        random.nextBytes(id);
        random.nextBytes(secret);
        String keyId = IntegrationKeyStore.KEY_ID_PREFIX + HexFormat.of().formatHex(id);
        jdbc.update("""
                INSERT INTO merchant_integration_keys (key_id, integration_id, secret_sha256, created_by, created_at)
                VALUES (?, ?, ?, ?, statement_timestamp())
                """, keyId, integration, sha256(secret), user);
        LOG.info("Integration key created keyId={} merchantId={} actorId={}", keyId, merchantId, user);
        return new CreatedKey(integration, key(keyId),
                "kp_int_" + keyId + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(secret));
    }

    /** Final. Works while the switch is off, so a key can't come back when it is turned on again. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Key revokeKey(UUID merchantId, String keyId) {
        access.merchant(merchantId);
        UUID user = access.principal().id();
        int revoked = jdbc.update("""
                UPDATE merchant_integration_keys k SET revoked_at = greatest(statement_timestamp(), k.created_at), revoked_by = ?
                  FROM merchant_integrations i
                 WHERE i.id = k.integration_id AND i.merchant_id = ? AND k.key_id = ? AND k.revoked_at IS NULL
                """, user, merchantId, keyId);
        if (revoked == 0) {
            boolean own = Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM merchant_integration_keys k JOIN merchant_integrations i ON i.id = k.integration_id
                                    WHERE i.merchant_id = ? AND k.key_id = ?)
                    """, Boolean.class, merchantId, keyId));
            if (own) throw new ConflictException(ErrorCode.API_KEY_ALREADY_REVOKED, "The key is already revoked");
            throw new EntityNotFoundException(ErrorCode.API_KEY_NOT_FOUND, "Key not found");
        }
        LOG.info("Integration key revoked keyId={} merchantId={} actorId={}", keyId, merchantId, user);
        return key(keyId);
    }

    private boolean operatorManaged(UUID merchantId) {
        return properties.bindings().stream().anyMatch(binding -> binding.merchantId().equals(merchantId));
    }

    private Key key(String keyId) {
        return keys("k.key_id = ?", keyId).getFirst();
    }

    private List<Key> keys(String condition, Object value) {
        return jdbc.query("""
                SELECT k.key_id, k.created_by, creator.username AS creator, k.created_at, k.revoked_at, k.revoked_by,
                       revoker.username AS revoker
                  FROM merchant_integration_keys k
                  JOIN demo_users creator ON creator.id = k.created_by
                  LEFT JOIN demo_users revoker ON revoker.id = k.revoked_by
                 WHERE\s""" + condition, MerchantIntegrationService::key, value);
    }

    private static Key key(ResultSet row, int index) throws SQLException {
        UUID revokedBy = row.getObject("revoked_by", UUID.class);
        var revokedAt = row.getTimestamp("revoked_at");
        return new Key(row.getString("key_id"), new Account(row.getObject("created_by", UUID.class), row.getString("creator")),
                row.getTimestamp("created_at").toInstant(), revokedAt == null ? null : revokedAt.toInstant(),
                revokedBy == null ? null : new Account(revokedBy, row.getString("revoker")));
    }

    private static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by every Java platform", impossible);
        }
    }
}
