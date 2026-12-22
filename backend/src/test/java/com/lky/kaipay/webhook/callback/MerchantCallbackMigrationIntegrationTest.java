package com.lky.kaipay.webhook.callback;

import com.lky.kaipay.AbstractPostgresIntegrationTest;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Upgrades a disposable V16 schema with retained rows, then tries direct SQL that the services would never write. */
class MerchantCallbackMigrationIntegrationTest extends AbstractPostgresIntegrationTest {
    private static final List<String> RETAINED = List.of("merchants", "customers", "demo_users", "demo_merchant_memberships",
            "merchant_integrations", "merchant_integration_keys", "merchant_webhook_endpoints", "payments");
    private final UUID user = UUID.randomUUID();
    private final UUID merchant = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private final UUID endpoint = UUID.randomUUID();
    private SingleConnectionDataSource source;
    private JdbcTemplate sql;
    private String schema;

    @BeforeEach void upgradeAnExistingDatabase() {
        schema = "callback_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        source = new SingleConnectionDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(), true);
        sql = new JdbcTemplate(source);
        flyway("16").migrate();
        sql.execute("SET search_path TO " + schema);
        sql.update("INSERT INTO demo_users (id, username, password_hash, role) VALUES (?, 'callback-user', 'synthetic-hash-fixture', 'MERCHANT')", user);
        sql.update("INSERT INTO merchant_webhook_endpoints (id, merchant_id, url, hostname, path, pins, key_id, secret_ref, state, created_by, reason_code) "
                + "VALUES (?, ?, 'https://receiver.example.test/hook', 'receiver.example.test', '/hook', ARRAY['8.8.8.8'], gen_random_uuid(), 'enrolled', 'ACTIVE', 'op', 'TEST')",
                endpoint, merchant);
        Map<String, String> before = retained();

        assertThat(flyway("17").migrate().migrationsExecuted).isEqualTo(1);
        flyway("17").validate();
        sql.execute("SET search_path TO " + schema);
        assertThat(retained()).as("V17 changes no existing row").isEqualTo(before);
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
            rows.put(table, sql.queryForObject("SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text), '[]')::text FROM " + table + " t", String.class));
        }
        return rows;
    }

    /** Columns in the order: decided, rotates, key, endpoint, ended, reason. */
    private void insert(String state, boolean decided, UUID rotates, boolean key, boolean activated, boolean ended, String reason) {
        UUID keyId = UUID.randomUUID();
        sql.update("INSERT INTO merchant_webhook_requests (id, merchant_id, url, state, rotates, requested_by, requested_at, decided_by, decided_at, key_id, "
                        + "secret_ref, endpoint_id, ended_by, ended_at, reason_code) VALUES (gen_random_uuid(), ?, 'http://127.0.0.1:9/hook', ?, ?, ?, now(), ?, "
                        + (decided ? "now()" : "NULL") + ", ?, ?, ?, ?, " + (ended ? "now()" : "NULL") + ", ?)",
                merchant, state, rotates, user, decided ? user : null, key ? keyId : null, key ? "portal-v1_0123456789abcdef_" + keyId : null,
                activated ? endpoint : null, ended ? user : null, reason);
    }

    /** What each state needs; everything else is refused by the named constraint. */
    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            // state, decided, key, endpoint, ended, reason, refused by
            "REQUESTED,false,false,false,false,-,-", "APPROVED,true,false,false,false,-,-", "APPROVED,true,true,false,false,-,-",
            "REJECTED,true,false,false,false,WRONG_ADDRESS,-", "WITHDRAWN,false,false,false,true,-,-", "WITHDRAWN,true,true,false,true,-,-",
            "ACTIVATED,true,true,true,false,-,-", "DISABLED,true,true,true,true,-,-", "REPLACED,true,true,true,true,-,-",
            "REVOKED,true,false,false,true,NOT_RECOGNIZED,-", "REVOKED,true,true,true,true,NOT_RECOGNIZED,-",
            "PAUSED,true,false,false,false,-,state", "REQUESTED,true,false,false,false,-,decision", "APPROVED,false,false,false,false,-,decision",
            "ACTIVATED,false,true,true,false,-,decision", "REQUESTED,false,true,false,false,-,key", "REJECTED,true,true,false,false,WRONG_ADDRESS,key",
            "ACTIVATED,true,true,false,false,-,endpoint", "APPROVED,true,true,true,false,-,endpoint", "REVOKED,true,false,true,true,X,endpoint",
            "WITHDRAWN,false,false,false,false,-,end", "APPROVED,true,false,false,true,-,end", "REJECTED,true,false,false,false,-,reason",
            "APPROVED,true,false,false,false,WRONG_ADDRESS,reason", "REVOKED,true,false,false,true,-,reason", "REJECTED,true,false,false,false,wrong,reason"})
    void aStateNeedsItsEvidence(String state, boolean decided, boolean key, boolean activated, boolean ended, String reason, String constraint) {
        if (constraint == null) {
            insert(state, decided, null, key, activated, ended, reason);
        } else {
            assertThatThrownBy(() -> insert(state, decided, null, key, activated, ended, reason)).isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("\"ck_merchant_webhook_requests_" + constraint + "\"");
        }
    }

    @Test void aRotationNeedsNoDecisionAndCannotHaveOne() {
        insert("ACTIVATED", true, null, true, true, false, null);
        UUID current = sql.queryForObject("SELECT id FROM merchant_webhook_requests", UUID.class);
        assertThatThrownBy(() -> insert("APPROVED", true, current, false, false, false, null)).hasMessageContaining("_decision");
        assertThatThrownBy(() -> insert("REQUESTED", false, current, false, false, false, null)).hasMessageContaining("_decision");
        insert("APPROVED", false, current, false, false, false, null);
        assertThatThrownBy(() -> insert("REQUESTED", false, null, false, false, false, null)).hasMessageContaining("ux_merchant_webhook_requests_open");
        assertThatThrownBy(() -> sql.update("UPDATE merchant_webhook_requests SET key_id = gen_random_uuid() WHERE state = 'APPROVED'"))
                .hasMessageContaining("_key");
        assertThatThrownBy(() -> sql.update("UPDATE merchant_webhook_requests SET key_id = gen_random_uuid(), secret_ref = 'enrolled-alias' WHERE state = 'APPROVED'"))
                .hasMessageContaining("_key");
    }

    /** Every pair of states: only the documented steps are possible, whatever the other columns say. */
    @Test void onlyTheDocumentedStepsArePossible() {
        Map<String, Set<String>> steps = Map.of("REQUESTED", Set.of("APPROVED", "REJECTED", "WITHDRAWN"),
                "APPROVED", Set.of("APPROVED", "ACTIVATED", "WITHDRAWN", "REVOKED"), "ACTIVATED", Set.of("DISABLED", "REVOKED", "REPLACED"),
                "DISABLED", Set.of("REVOKED", "REPLACED"));
        for (CallbackState from : CallbackState.values()) for (CallbackState to : CallbackState.values()) {
            sql.update("DELETE FROM merchant_webhook_requests");
            boolean activated = Set.of("ACTIVATED", "DISABLED", "REPLACED").contains(from.name());
            boolean reasoned = Set.of("REJECTED", "REVOKED").contains(from.name());
            insert(from.name(), !from.name().equals("REQUESTED"), null, activated, activated, Set.of("WITHDRAWN", "DISABLED", "REVOKED", "REPLACED").contains(from.name()),
                    reasoned ? "WRONG_ADDRESS" : null);
            String refusal = null;
            try { sql.update("UPDATE merchant_webhook_requests SET state = ?", to.name()); }
            catch (DataAccessException refused) { refusal = refused.getMessage(); }
            boolean allowed = steps.getOrDefault(from.name(), Set.of()).contains(to.name());
            // An allowed step may still miss its evidence, which a constraint reports.
            assertThat(refusal != null && refusal.contains("cannot move from")).as(from + " to " + to).isEqualTo(!allowed);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"id = gen_random_uuid()", "url = 'http://127.0.0.1:9/other'", "requested_at = now() + interval '1 second'", "rotates = id",
            "merchant_id = '22222222-2222-2222-2222-222222222222'", "decided_at = now() + interval '1 second'",
            "state = 'DISABLED', ended_by = decided_by, ended_at = now(), key_id = gen_random_uuid()",
            "state = 'REVOKED', reason_code = 'X', ended_by = decided_by, ended_at = now(), endpoint_id = NULL"})
    void anActiveCallbackKeepsWhatWasApproved(String change) {
        insert("ACTIVATED", true, null, true, true, false, null);
        assertThatThrownBy(() -> sql.update("UPDATE merchant_webhook_requests SET " + change)).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageMatching("(?s).*(cannot change|changes only before).*").hasMessageNotContaining("cannot move");
    }

    @Test void aTestResultIsWrittenOnce() {
        insert("APPROVED", true, null, true, false, false, null);
        sql.update("INSERT INTO merchant_webhook_tests (id, request_id, key_id, started_by, started_at, result) "
                + "SELECT gen_random_uuid(), id, key_id, requested_by, now(), 'STARTED' FROM merchant_webhook_requests");
        for (String refused : List.of("result = 'ACCEPTED'", "completed_at = now()", "result = 'TIMEOUT', completed_at = now(), proven = TRUE",
                "result = 'ACCEPTED', completed_at = now(), http_status = 99", "result = 'ACCEPTED', completed_at = now(), started_at = now() + interval '1 day'")) {
            assertThatThrownBy(() -> sql.update("UPDATE merchant_webhook_tests SET " + refused)).as(refused).isInstanceOf(DataIntegrityViolationException.class);
        }
        sql.update("UPDATE merchant_webhook_tests SET result = 'ACCEPTED', completed_at = now(), http_status = 200, proven = TRUE");
        assertThatThrownBy(() -> sql.update("UPDATE merchant_webhook_tests SET proven = FALSE")).hasMessageContaining("cannot change");
    }
}
