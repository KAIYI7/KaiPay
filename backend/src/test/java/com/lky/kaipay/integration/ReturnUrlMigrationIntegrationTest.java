package com.lky.kaipay.integration;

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

/** Upgrades a disposable V18 schema with retained rows, then tries direct SQL that the service would never write. */
class ReturnUrlMigrationIntegrationTest extends AbstractPostgresIntegrationTest {
    private static final List<String> RETAINED = List.of("merchants", "customers", "demo_users", "payments", "merchant_integrations",
            "merchant_integration_keys", "merchant_webhook_requests", "integration_checkouts");
    private final UUID user = UUID.randomUUID();
    private final UUID merchant = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private SingleConnectionDataSource source;
    private JdbcTemplate sql;
    private String schema;

    @BeforeEach void upgradeAnExistingDatabase() {
        schema = "return_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        source = new SingleConnectionDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(), true);
        sql = new JdbcTemplate(source);
        flyway("18").migrate();
        sql.execute("SET search_path TO " + schema);
        UUID integration = UUID.randomUUID();
        sql.update("INSERT INTO demo_users (id, username, password_hash, role) VALUES (?, 'someone', 'synthetic-hash-fixture', 'MERCHANT')", user);
        sql.update("INSERT INTO merchant_integrations SELECT ?, ?, id, ?, now() FROM customers WHERE merchant_id = ? LIMIT 1", integration, merchant, user, merchant);
        sql.update("INSERT INTO integration_checkouts VALUES (?, gen_random_uuid(), 100, decode(repeat('ab', 32), 'hex'), now(), now() + interval '1 hour')", integration);
        Map<String, String> before = retained();

        assertThat(flyway("19").migrate().migrationsExecuted).isEqualTo(1);
        flyway("19").validate();
        sql.execute("SET search_path TO " + schema);
        assertThat(retained()).as("V19 changes no existing row").isEqualTo(before);
        assertThat(sql.queryForObject("SELECT count(*) FROM merchant_return_urls", Long.class)).isZero();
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

    private void insert(String state, boolean decided, boolean ended, String reason) {
        sql.update("INSERT INTO merchant_return_urls (id, merchant_id, url, state, requested_by, requested_at, decided_by, decided_at, ended_by, ended_at, reason_code) "
                        + "VALUES (gen_random_uuid(), ?, 'http://127.0.0.1:9/', ?, ?, now(), ?, " + (decided ? "now()" : "NULL") + ", ?, " + (ended ? "now()" : "NULL") + ", ?)",
                merchant, state, user, decided ? user : null, ended ? user : null, reason);
    }

    private void insert(ReturnUrlState state) {
        insert(state.name(), !Set.of("REQUESTED", "WITHDRAWN").contains(state.name()), Set.of("WITHDRAWN", "REPLACED", "REMOVED", "REVOKED").contains(state.name()),
                Set.of("REJECTED", "REVOKED").contains(state.name()) ? "WRONG_ADDRESS" : null);
    }

    /** What each state needs; everything else is refused by the named constraint. */
    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            // state, decided, ended, reason, refused by
            "PAUSED,true,false,-,state", "REQUESTED,true,false,-,decision", "WITHDRAWN,true,true,-,decision", "APPROVED,false,false,-,decision",
            "REJECTED,false,false,WRONG_ADDRESS,decision", "REMOVED,false,true,-,decision", "REQUESTED,false,true,-,end", "APPROVED,true,true,-,end",
            "REJECTED,true,true,WRONG_ADDRESS,end", "WITHDRAWN,false,false,-,end", "REPLACED,true,false,-,end", "REMOVED,true,false,-,end",
            "REVOKED,true,false,WRONG_ADDRESS,end", "REJECTED,true,false,-,reason", "REVOKED,true,true,-,reason", "APPROVED,true,false,WRONG_ADDRESS,reason",
            "REMOVED,true,true,WRONG_ADDRESS,reason", "REVOKED,true,true,wrong,reason"})
    void aStateNeedsItsEvidence(String state, boolean decided, boolean ended, String reason, String constraint) {
        assertThatThrownBy(() -> insert(state, decided, ended, reason)).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("\"ck_merchant_return_urls_" + constraint + "\"");
    }

    @Test void aMerchantHasAtMostOneOpenRequestAndOneApprovedAddress() {
        for (ReturnUrlState state : ReturnUrlState.values()) insert(state);
        assertThatThrownBy(() -> insert(ReturnUrlState.REQUESTED)).hasMessageContaining("ux_merchant_return_urls_open");
        assertThatThrownBy(() -> insert(ReturnUrlState.APPROVED)).hasMessageContaining("ux_merchant_return_urls_approved");
        for (var ended : List.of(ReturnUrlState.REJECTED, ReturnUrlState.WITHDRAWN, ReturnUrlState.REPLACED, ReturnUrlState.REMOVED, ReturnUrlState.REVOKED)) insert(ended);
    }

    /** Every pair of states: only the documented steps are possible, whatever the other columns say. */
    @Test void onlyTheDocumentedStepsArePossible() {
        Map<String, Set<String>> steps = Map.of("REQUESTED", Set.of("APPROVED", "REJECTED", "WITHDRAWN"), "APPROVED", Set.of("REPLACED", "REMOVED", "REVOKED"));
        for (ReturnUrlState from : ReturnUrlState.values()) for (ReturnUrlState to : ReturnUrlState.values()) {
            sql.update("DELETE FROM merchant_return_urls");
            insert(from);
            String refusal = null;
            try { sql.update("UPDATE merchant_return_urls SET state = ?", to.name()); }
            catch (DataAccessException refused) { refusal = refused.getMessage(); }
            // An allowed step may still miss its evidence, which a constraint reports.
            assertThat(refusal != null && refusal.contains("cannot move from")).as(from + " to " + to)
                    .isEqualTo(!steps.getOrDefault(from.name(), Set.of()).contains(to.name()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"id = gen_random_uuid()", "url = 'http://127.0.0.1:9/other'", "requested_at = now() + interval '1 second'", "requested_by = gen_random_uuid()",
            "merchant_id = '22222222-2222-2222-2222-222222222222'", "decided_at = now() + interval '1 second'", "decided_by = gen_random_uuid()"})
    void anApprovedAddressKeepsWhatWasApproved(String change) {
        insert(ReturnUrlState.APPROVED);
        assertThatThrownBy(() -> sql.update("UPDATE merchant_return_urls SET state = 'REMOVED', ended_by = decided_by, ended_at = now(), " + change))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("cannot change");
        assertThat(sql.update("UPDATE merchant_return_urls SET state = 'REMOVED', ended_by = decided_by, ended_at = now()")).isEqualTo(1);
    }
}
