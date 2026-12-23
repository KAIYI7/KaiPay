package com.lky.kaipay.integration;

import com.lky.kaipay.AbstractPostgresIntegrationTest;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Upgrades a disposable V17 schema with retained rows, then tries direct SQL that the service would never write. */
class CheckoutMigrationIntegrationTest extends AbstractPostgresIntegrationTest {
    private static final List<String> RETAINED = List.of("merchants", "customers", "demo_users", "payments",
            "merchant_integrations", "merchant_integration_keys", "merchant_webhook_requests");
    private final UUID user = UUID.randomUUID();
    private final UUID integration = UUID.randomUUID();
    private final UUID reference = UUID.randomUUID();
    private final UUID merchant = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private SingleConnectionDataSource source;
    private JdbcTemplate sql;
    private String schema;

    @BeforeEach void upgradeAnExistingDatabase() {
        schema = "checkout_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        source = new SingleConnectionDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(), true);
        sql = new JdbcTemplate(source);
        flyway("17").migrate();
        sql.execute("SET search_path TO " + schema);
        sql.update("INSERT INTO demo_users (id, username, password_hash, role) VALUES (?, 'someone', 'synthetic-hash-fixture', 'MERCHANT')", user);
        UUID customer = sql.queryForList("SELECT id FROM customers WHERE merchant_id = ? LIMIT 1", UUID.class, merchant).getFirst();
        sql.update("INSERT INTO merchant_integrations VALUES (?, ?, ?, ?, now())", integration, merchant, customer, user);
        sql.update("INSERT INTO merchant_integration_keys (key_id, integration_id, secret_sha256, created_by, created_at) "
                + "VALUES ('m_0123456789abcdef', ?, decode(repeat('ab', 32), 'hex'), ?, now())", integration, user);
        sql.update("INSERT INTO payments (merchant_id, customer_id, amount_cents, currency, status, idempotency_key) "
                + "VALUES (?, ?, 100, 'MYR', 'CREATED', 'int1:retained')", merchant, customer);
        Map<String, String> before = retained();

        assertThat(flyway("18").migrate().migrationsExecuted).isEqualTo(1);
        flyway("18").validate();
        sql.execute("SET search_path TO " + schema);

        assertThat(retained()).as("V18 changes no existing row").isEqualTo(before);
        assertThat(sql.queryForObject("SELECT count(*) FROM integration_checkouts", Long.class)).isZero();
        insert(integration.toString(), reference, "100", 32, "ab", "interval '30 minutes'");
    }

    @AfterEach void dropSchema() {
        sql.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        source.destroy();
    }

    private Flyway flyway(String target) {
        return Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .schemas(schema).target(target).load();
    }

    private Map<String, String> retained() {
        var rows = new HashMap<String, String>();
        for (String table : RETAINED) {
            rows.put(table, sql.queryForObject("SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text), '[]')::text FROM "
                    + table + " t", String.class));
        }
        return rows;
    }

    private void insert(String integration, UUID reference, String amount, int bytes, String fill, String lifetime) {
        sql.update("INSERT INTO integration_checkouts VALUES (?::uuid, ?, " + amount + ", decode(repeat(?, ?), 'hex'), now(), now() + " + lifetime + ")",
                integration, reference, fill, bytes);
    }

    @Test void onlyTheLinkAndItsExpiryChange() {
        assertThat(sql.update("UPDATE integration_checkouts SET token_sha256 = decode(repeat('cd', 32), 'hex'), "
                + "expires_at = now() + interval '1 hour'")).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"integration_id = gen_random_uuid()", "client_reference = gen_random_uuid()", "amount_cents = 101",
            "created_at = created_at - interval '1 second'"})
    void nothingElseChanges(String change) {
        assertThatThrownBy(() -> sql.update("UPDATE integration_checkouts SET " + change + ", token_sha256 = decode(repeat('cd', 32), 'hex')"))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("Only the link");
    }

    /** Each row breaks only the constraint it names. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"0 | 32 | cd | interval '1 hour' | ck_integration_checkouts_amount",
            "1000000001 | 32 | cd | interval '1 hour' | ck_integration_checkouts_amount",
            "100 | 31 | cd | interval '1 hour' | ck_integration_checkouts_token",
            "100 | 32 | ab | interval '1 hour' | uk_integration_checkouts_token",
            "100 | 32 | cd | interval '0' | ck_integration_checkouts_expiry"})
    void constraintsRefuseRowsTheServiceNeverWrites(String amount, int bytes, String fill, String lifetime, String constraint) {
        assertThatThrownBy(() -> insert(integration.toString(), UUID.randomUUID(), amount, bytes, fill, lifetime))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("\"" + constraint + "\"");
    }

    @Test void aCheckoutBelongsToOneReferenceOfAnIntegrationMadeInThePortal() {
        assertThatThrownBy(() -> insert(integration.toString(), reference, "100", 32, "cd", "interval '1 hour'"))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("pk_integration_checkouts");
        assertThatThrownBy(() -> insert(UUID.randomUUID().toString(), reference, "100", 32, "cd", "interval '1 hour'"))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("fk_integration_checkouts_integration");
        sql.update("DELETE FROM merchant_integration_keys");
        assertThatThrownBy(() -> sql.update("DELETE FROM merchant_integrations"))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("fk_integration_checkouts_integration");
    }
}
