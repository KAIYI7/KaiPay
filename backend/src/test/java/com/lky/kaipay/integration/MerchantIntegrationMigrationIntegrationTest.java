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

/** Upgrades a disposable V15 schema with retained rows, then tries direct SQL that the service would never write. */
class MerchantIntegrationMigrationIntegrationTest extends AbstractPostgresIntegrationTest {
    private static final List<String> RETAINED = List.of("merchants", "customers", "demo_users", "demo_merchant_memberships",
            "merchant_status_events", "merchant_applications", "merchant_user_invitations", "payments");
    private static final String KEY = "m_0123456789abcdef";

    private final UUID user = UUID.randomUUID();
    private final UUID colleague = UUID.randomUUID();
    private final UUID integration = UUID.randomUUID();
    private final UUID merchant = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private UUID customer;
    private SingleConnectionDataSource source;
    private JdbcTemplate sql;
    private String schema;

    @BeforeEach void upgradeAnExistingDatabase() {
        schema = "integration_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        source = new SingleConnectionDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(), true);
        sql = new JdbcTemplate(source);
        flyway("15").migrate();
        sql.execute("SET search_path TO " + schema);
        for (UUID id : List.of(user, colleague)) {
            sql.update("INSERT INTO demo_users (id, username, password_hash, role) VALUES (?, ?, 'synthetic-hash-fixture', 'MERCHANT')",
                    id, id.toString());
        }
        sql.update("INSERT INTO demo_merchant_memberships VALUES (?, ?)", user, merchant);
        customer = sql.queryForList("SELECT id FROM customers WHERE merchant_id = ? LIMIT 1", UUID.class, merchant).getFirst();
        sql.update("INSERT INTO payments (merchant_id, customer_id, amount_cents, currency, status, idempotency_key) "
                + "VALUES (?, ?, 100, 'MYR', 'CREATED', 'int1:retained')", merchant, customer);
        Map<String, String> before = retained();

        assertThat(flyway("16").migrate().migrationsExecuted).isEqualTo(1);
        flyway("16").validate();
        sql.execute("SET search_path TO " + schema);

        assertThat(retained()).as("V16 changes no existing row").isEqualTo(before);
        assertThat(sql.queryForObject("SELECT (SELECT count(*) FROM merchant_integrations) + (SELECT count(*) FROM "
                + "merchant_integration_keys)", Long.class)).isZero();
        sql.update("INSERT INTO merchant_integrations VALUES (?, ?, ?, ?, now())", integration, merchant, customer, user);
        sql.update("INSERT INTO merchant_integration_keys (key_id, integration_id, secret_sha256, created_by, created_at) "
                + "VALUES (?, ?, decode(repeat('ab', 32), 'hex'), ?, now() - interval '1 hour')", KEY, integration, user);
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

    @ParameterizedTest
    @ValueSource(strings = {"id = gen_random_uuid()", "merchant_id = '22222222-2222-2222-2222-222222222222'",
            "customer_id = customer_id", "created_by = created_by", "created_at = now()"})
    void anIntegrationNeverChanges(String change) {
        assertThatThrownBy(() -> sql.update("UPDATE merchant_integrations SET " + change)).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("never changes");
    }

    @Test void aMerchantHasOneIntegrationAndItsPeopleAndRowsCannotBeDeleted() {
        assertThatThrownBy(() -> sql.update("INSERT INTO merchant_integrations VALUES (?, ?, ?, ?, now())", UUID.randomUUID(),
                merchant, customer, user)).isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("uk_merchant_integrations_merchant");
        for (String row : List.of("demo_users WHERE id = '" + user + "'", "merchant_integrations")) {
            assertThatThrownBy(() -> sql.update("DELETE FROM " + row)).isInstanceOf(DataIntegrityViolationException.class);
        }
    }

    @Test void aKeyIsRevokedOnceByAUserOrAnOperator() {
        sql.update("UPDATE merchant_integration_keys SET revoked_at = now(), revoked_by = ?", colleague);
        assertThatThrownBy(() -> sql.update("UPDATE merchant_integration_keys SET revoked_at = NULL, revoked_by = NULL"))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("changes only once");
        assertThatThrownBy(() -> sql.update("UPDATE merchant_integration_keys SET revoked_by = ?", user))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("changes only once");
        sql.update("INSERT INTO merchant_integration_keys (key_id, integration_id, secret_sha256, created_by, created_at) "
                + "VALUES ('m_fedcba9876543210', ?, decode(repeat('cd', 32), 'hex'), ?, now())", integration, user);
        assertThat(sql.update("UPDATE merchant_integration_keys SET revoked_at = now(), revoked_operator = 'first-op', revoke_reason = 'LEFT' "
                + "WHERE key_id = 'm_fedcba9876543210'")).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"key_id = 'm_1111111111111111'", "integration_id = gen_random_uuid()",
            "secret_sha256 = decode(repeat('00', 32), 'hex')", "created_by = '%s'", "created_at = now()"})
    void revokingCannotRewriteTheKey(String change) {
        assertThatThrownBy(() -> sql.update("UPDATE merchant_integration_keys SET revoked_at = now(), revoked_by = ?, "
                + change.formatted(colleague), user)).isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("changes only once");
    }

    /** Each row breaks only the constraint it names. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "'first' | 32 | NULL | NULL | NULL | NULL | id", "'m_0123456789ABCDEF' | 32 | NULL | NULL | NULL | NULL | id",
            "'m_1111111111111111' | 31 | NULL | NULL | NULL | NULL | secret",
            "'m_1111111111111111' | 32 | now() | NULL | NULL | NULL | revoker",
            "'m_1111111111111111' | 32 | NULL | USER | NULL | NULL | revoker",
            "'m_1111111111111111' | 32 | now() | USER | 'op' | 'LEFT' | revoker",
            "'m_1111111111111111' | 32 | now() | NULL | 'op' | NULL | operator_reason",
            "'m_1111111111111111' | 32 | now() | USER | NULL | 'LEFT' | operator_reason",
            "'m_1111111111111111' | 32 | now() | NULL | 'o p' | 'LEFT' | operator",
            "'m_1111111111111111' | 32 | now() | NULL | 'op' | 'left' | reason",
            "'m_1111111111111111' | 32 | now() - interval '1 day' | USER | NULL | NULL | revoked_time"})
    void constraintsRefuseRowsTheServiceNeverWrites(String id, int bytes, String revokedAt, String revokedBy, String operator,
                                                    String reason, String constraint) {
        String revoker = "USER".equals(revokedBy) ? "'" + user + "'" : revokedBy;
        assertThatThrownBy(() -> sql.update("INSERT INTO merchant_integration_keys VALUES (" + id + ", ?, decode(repeat('cd', ?), 'hex'), ?, "
                + "now(), " + revokedAt + ", " + revoker + ", " + operator + ", " + reason + ")", integration, bytes, user))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("\"ck_merchant_integration_keys_" + constraint + "\"");
    }

    @Test void twoKeysNeverShareASecret() {
        assertThatThrownBy(() -> sql.update("INSERT INTO merchant_integration_keys (key_id, integration_id, secret_sha256, created_by, "
                + "created_at) SELECT 'm_1111111111111111', integration_id, secret_sha256, created_by, created_at FROM merchant_integration_keys"))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("uk_merchant_integration_keys_secret");
    }
}
