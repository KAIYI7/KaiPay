package com.lky.kaipay.integration;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Repository
class CheckoutStore {
    static final int PAYABLE_MINUTES = 30;
    /** After that the link still shows the result for this long. */
    static final int VISIBLE_HOURS = 24;
    private final JdbcTemplate jdbc;

    CheckoutStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /**
     * keyed is false once every key of the integration is revoked. secondsLeft is 0 exactly when the link has expired.
     * returnUrl is the merchant's approved return address, or null.
     */
    record Checkout(IntegrationBinding binding, UUID reference, long amount, String merchantName, boolean keyed,
                    Instant expiresAt, long secondsLeft, String returnUrl) {}

    /**
     * Makes the checkout, or gives an existing one a new link and new time; the earlier link stops working. Returns
     * when it expires, or empty if the reference already has another amount.
     */
    Optional<Instant> open(IntegrationBinding binding, UUID reference, long amount, CheckoutToken token) {
        return jdbc.query(connection -> {
            PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO integration_checkouts AS c
                           (integration_id, client_reference, amount_cents, token_sha256, created_at, expires_at)
                    VALUES (?, ?, ?, ?, statement_timestamp(), statement_timestamp() + make_interval(mins => ?))
                    ON CONFLICT (integration_id, client_reference) DO UPDATE
                       SET token_sha256 = excluded.token_sha256, expires_at = excluded.expires_at
                     WHERE c.amount_cents = excluded.amount_cents
                    RETURNING expires_at
                    """);
            statement.setQueryTimeout(2);
            statement.setObject(1, binding.integrationId());
            statement.setObject(2, reference);
            statement.setLong(3, amount);
            statement.setBytes(4, token.digest());
            statement.setInt(5, PAYABLE_MINUTES);
            return statement;
        }, (row, index) -> row.getTimestamp("expires_at").toInstant()).stream().findFirst();
    }

    Optional<Checkout> find(CheckoutToken token) {
        return jdbc.query(connection -> {
            PreparedStatement statement = connection.prepareStatement("""
                    SELECT c.client_reference, c.amount_cents, c.expires_at, i.id, i.merchant_id, i.customer_id, m.name, r.url AS return_url,
                           greatest(0, ceil(extract(epoch FROM c.expires_at - statement_timestamp())))::bigint AS seconds_left,
                           EXISTS (SELECT 1 FROM merchant_integration_keys k
                                    WHERE k.integration_id = i.id AND k.revoked_at IS NULL) AS keyed
                      FROM integration_checkouts c
                      JOIN merchant_integrations i ON i.id = c.integration_id
                      JOIN merchants m ON m.id = i.merchant_id
                      LEFT JOIN merchant_return_urls r ON r.merchant_id = i.merchant_id AND r.state = 'APPROVED'
                     WHERE c.token_sha256 = ? AND statement_timestamp() < c.expires_at + make_interval(hours => ?)
                    """);
            statement.setQueryTimeout(2);
            statement.setBytes(1, token.digest());
            statement.setInt(2, VISIBLE_HOURS);
            return statement;
        }, (row, index) -> new Checkout(
                new IntegrationKeyStore.MerchantBinding(row.getObject("id", UUID.class), row.getObject("merchant_id", UUID.class),
                        row.getObject("customer_id", UUID.class)),
                row.getObject("client_reference", UUID.class), row.getLong("amount_cents"), row.getString("name"),
                row.getBoolean("keyed"), row.getTimestamp("expires_at").toInstant(), row.getLong("seconds_left"),
                row.getString("return_url")))
                .stream().findFirst();
    }
}
