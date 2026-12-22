package com.lky.kaipay.integration;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.security.MessageDigest;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Portal keys as the machine API and the operator command use them. JDBC only: the command has no Spring context. */
@Repository
public class IntegrationKeyStore {
    /** Key IDs made in the portal start with this. The operator's configuration may not use it. */
    static final String KEY_ID_PREFIX = "m_";
    private final JdbcTemplate jdbc;

    public IntegrationKeyStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    record MerchantBinding(UUID integrationId, UUID merchantId, UUID customerId) implements IntegrationBinding {
        @Override public boolean merchantManaged() { return true; }
    }
    private record Stored(byte[] digest, MerchantBinding binding) {}

    /** Read for every request, so a revoked key stops working at once. */
    Optional<IntegrationBinding> find(String keyId, byte[] digest) {
        List<Stored> active = jdbc.query(connection -> {
            var statement = connection.prepareStatement("""
                    SELECT k.secret_sha256, i.id, i.merchant_id, i.customer_id
                      FROM merchant_integration_keys k JOIN merchant_integrations i ON i.id = k.integration_id
                     WHERE k.key_id = ? AND k.revoked_at IS NULL
                    """);
            statement.setQueryTimeout(2);
            statement.setString(1, keyId);
            return statement;
        }, (row, index) -> new Stored(row.getBytes("secret_sha256"), new MerchantBinding(row.getObject("id", UUID.class),
                row.getObject("merchant_id", UUID.class), row.getObject("customer_id", UUID.class))));
        return active.stream().filter(key -> MessageDigest.isEqual(key.digest(), digest))
                .map(key -> (IntegrationBinding) key.binding()).findFirst();
    }

    /**
     * Revokes every active key of a merchant, whatever the merchant's status, and returns their IDs; empty for an
     * unknown merchant. Run it in a transaction: the lock waits for a key that is being created. It can't stop a user
     * who creates another afterwards.
     */
    public Optional<List<String>> revokeAll(UUID merchantId, String operator, String reasonCode) {
        if (jdbc.queryForList("SELECT id FROM merchants WHERE id = ? FOR NO KEY UPDATE", UUID.class, merchantId).isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(jdbc.queryForList("""
                UPDATE merchant_integration_keys k
                   SET revoked_at = greatest(statement_timestamp(), k.created_at), revoked_operator = ?, revoke_reason = ?
                  FROM merchant_integrations i
                 WHERE i.id = k.integration_id AND i.merchant_id = ? AND k.revoked_at IS NULL
                RETURNING k.key_id
                """, String.class, operator, reasonCode, merchantId));
    }
}
