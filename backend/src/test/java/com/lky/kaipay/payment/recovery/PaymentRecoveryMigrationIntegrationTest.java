package com.lky.kaipay.payment.recovery;

import com.lky.kaipay.AbstractPostgresIntegrationTest;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Upgrades a disposable V19 schema with an unfinished payment, then tries direct SQL that recovery would never write. */
class PaymentRecoveryMigrationIntegrationTest extends AbstractPostgresIntegrationTest {
    private static final List<String> RETAINED = List.of("merchants", "customers", "payments", "payment_events_outbox",
            "simulated_authorization_operations", "consumed_events", "dead_letter_events");
    private final UUID merchant = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private final UUID payment = UUID.randomUUID();
    private final UUID event = UUID.randomUUID();
    private SingleConnectionDataSource source;
    private JdbcTemplate sql;
    private String schema;

    @BeforeEach void upgradeAnExistingDatabase() {
        schema = "recovery_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        source = new SingleConnectionDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(), true);
        sql = new JdbcTemplate(source);
        flyway("19").migrate();
        sql.execute("SET search_path TO " + schema);
        sql.update("INSERT INTO payments (id, merchant_id, customer_id, amount_cents, currency, status, idempotency_key, created_at) "
                + "SELECT ?, merchant_id, id, 5000, 'MYR', 'CREATED', 'retained', now() - interval '1 hour' FROM customers WHERE merchant_id = ? LIMIT 1", payment, merchant);
        sql.update("INSERT INTO payment_events_outbox (id, aggregate_type, aggregate_id, event_type, payload, status, published_at) "
                + "VALUES (?, 'PAYMENT', ?, 'PaymentInitiatedEvent', '{}', 'PUBLISHED', now() - interval '1 hour')", event, payment.toString());
        Map<String, String> before = retained();

        assertThat(flyway("20").migrate().migrationsExecuted).isEqualTo(1);
        flyway("20").validate();
        sql.execute("SET search_path TO " + schema);
        assertThat(retained()).as("V20 changes no existing row").isEqualTo(before);
        assertThat(resends()).isZero();
    }

    @AfterEach void dropSchema() {
        sql.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        source.destroy();
    }

    @Test void aPaymentFromBeforeTheUpgradeIsFound() {
        assertThat(new PaymentRecovery(sql, 3).sendAgain()).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT status FROM payment_events_outbox WHERE id = ?", String.class, event)).isEqualTo("PENDING");
        assertThat(resends()).isEqualTo(1);
    }

    @Test void aNoteNeverChangesAndKeepsItsEvent() {
        insert(event, 1, "CREATED", "NONE");
        assertThatThrownBy(() -> sql.update("UPDATE payment_event_resends SET number = 2"))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("immutable");
        assertThatThrownBy(() -> insert(event, 1, "CREATED", "NONE")).hasMessageContaining("pk_payment_event_resends");
        assertThatThrownBy(() -> sql.update("DELETE FROM payment_events_outbox")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(UUID.randomUUID(), 1, "CREATED", "NONE")).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(resends()).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"0,CREATED,NONE,number", "1,CREATED,UNRESOLVED,state", "1,PROCESSING,NONE,state", "1,AUTHORIZED,APPROVED,state", "1,PROCESSING,TIMEOUT,state"})
    void anImpossibleNoteIsRefused(int number, String status, String answer, String constraint) {
        assertThatThrownBy(() -> insert(event, number, status, answer)).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_payment_event_resends_" + constraint);
    }

    private void insert(UUID outbox, int number, String status, String answer) {
        sql.update("INSERT INTO payment_event_resends (outbox_id, number, payment_id, payment_status, answer, previous_published_at) VALUES (?, ?, ?, ?, ?, now())",
                outbox, number, payment, status, answer);
    }

    private long resends() { return sql.queryForObject("SELECT count(*) FROM payment_event_resends", Long.class); }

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
}
