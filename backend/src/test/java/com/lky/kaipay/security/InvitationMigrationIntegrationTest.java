package com.lky.kaipay.security;

import com.lky.kaipay.AbstractPostgresIntegrationTest;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Upgrades a disposable V14 schema with retained rows, then tries direct SQL that the service would never write. */
class InvitationMigrationIntegrationTest extends AbstractPostgresIntegrationTest {

    private static final List<String> RETAINED = List.of("merchants", "customers", "demo_users", "demo_merchant_memberships",
            "merchant_status_events", "merchant_applications", "merchant_application_events", "payments");

    private final UUID admin = UUID.randomUUID();
    private final UUID otherAdmin = UUID.randomUUID();
    private final UUID merchantUser = UUID.randomUUID();

    private SingleConnectionDataSource source;
    private JdbcTemplate sql;
    private String schema;

    @BeforeEach
    void upgradeAnExistingDatabase() {
        schema = "invitation_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        source = new SingleConnectionDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(), true);
        sql = new JdbcTemplate(source);
        flyway("14").migrate();
        sql.execute("SET search_path TO " + schema);
        for (UUID id : List.of(admin, otherAdmin, merchantUser)) {
            sql.update("INSERT INTO demo_users (id, username, password_hash, role) VALUES (?, ?, 'synthetic-hash-fixture', ?)",
                    id, id.toString(), id.equals(merchantUser) ? "MERCHANT" : "ADMIN");
        }
        UUID application = UUID.randomUUID();
        sql.update("""
                INSERT INTO merchant_applications (id, applicant_user_id, status, version, legal_name, business_type,
                    registration_number, contact_email, description, registry_check)
                VALUES (?, ?, 'SUBMITTED', 1, 'Retained Kedai', 'RETAIL', 'SIM-12345678', 'a@retained.example', 'Kept', 'MATCH')
                """, application, merchantUser);
        sql.update("""
                INSERT INTO merchant_application_events (application_id, version, to_status, actor_user_id, registry_check)
                VALUES (?, 1, 'SUBMITTED', ?, 'MATCH')
                """, application, merchantUser);
        Map<String, String> before = retained();

        assertThat(flyway("15").migrate().migrationsExecuted).isEqualTo(1);
        flyway("15").validate();
        sql.execute("SET search_path TO " + schema);

        assertThat(retained()).as("V15 changes no existing row").isEqualTo(before);
        assertThat(sql.queryForObject("SELECT count(*) FROM merchant_user_invitations", Long.class)).isZero();
    }

    @AfterEach
    void dropSchema() {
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

    /** An open invitation created a day ago, valid for two days. */
    private UUID open(String username) {
        UUID id = UUID.randomUUID();
        sql.update("""
                INSERT INTO merchant_user_invitations (id, username, code_hash, status, invited_by, created_at, expires_at)
                VALUES (?, ?, decode(md5(random()::text) || md5(random()::text), 'hex'), 'OPEN', ?, now() - interval '1 day',
                    now() + interval '1 day')
                """, id, username, admin);
        return id;
    }

    @Test
    void aValidRowCanBeWrittenAndClosedOnce() {
        UUID id = open("valid.one");
        sql.update("UPDATE merchant_user_invitations SET status = 'ACCEPTED', user_id = ?, closed_at = now() WHERE id = ?", merchantUser, id);
        assertThatThrownBy(() -> sql.update("UPDATE merchant_user_invitations SET status = 'CANCELLED', user_id = NULL, "
                + "cancelled_by = ? WHERE id = ?", admin, id)).as("a closed row never changes").isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("changes only once");
        assertThatThrownBy(() -> sql.update("DELETE FROM demo_users WHERE id = ?", merchantUser))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> sql.update("DELETE FROM demo_users WHERE id = ?", admin))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "username = 'renamed'", "code_hash = decode(repeat('00', 32), 'hex')", "invited_by = '%s'",
            "created_at = created_at - interval '1 second'", "expires_at = expires_at + interval '1 day'",
            "id = gen_random_uuid()", "status = 'OPEN'"})
    void theTriggerKeepsWhatTheRowSays(String change) {
        UUID id = open("kept.one");
        String set = change.formatted(otherAdmin);
        assertThatThrownBy(() -> sql.update("UPDATE merchant_user_invitations SET " + set + " WHERE id = ?", id))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("changes only once");
        // Even together with a valid closing change.
        if (!set.startsWith("status")) {
            assertThatThrownBy(() -> sql.update("UPDATE merchant_user_invitations SET status = 'CANCELLED', cancelled_by = ?, "
                    + "closed_at = now(), " + set + " WHERE id = ?", admin, id)).isInstanceOf(DataIntegrityViolationException.class);
        }
    }

    /** PostgreSQL checks CHECK constraints in name order, so each row breaks only the constraint it names. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "'Capital' | decode(repeat('ab', 32), 'hex') | 'OPEN' | now() | now() + interval '1 day' | NULL | NULL | NULL | username",
            "'with@sign' | decode(repeat('ab', 32), 'hex') | 'OPEN' | now() | now() + interval '1 day' | NULL | NULL | NULL | username",
            "'short.code' | decode(repeat('ab', 31), 'hex') | 'OPEN' | now() | now() + interval '1 day' | NULL | NULL | NULL | code",
            "'bad.status' | decode(repeat('ab', 32), 'hex') | 'PENDING' | now() | now() + interval '1 day' | now() | NULL | NULL | status",
            "'no.window' | decode(repeat('ab', 32), 'hex') | 'OPEN' | now() | now() | NULL | NULL | NULL | expiry",
            "'open.closed' | decode(repeat('ab', 32), 'hex') | 'OPEN' | now() | now() + interval '1 day' | now() | NULL | NULL | closed",
            "'accepted.nobody' | decode(repeat('ab', 32), 'hex') | 'ACCEPTED' | now() | now() + interval '1 day' | now() | NULL | NULL | accepted",
            "'accepted.late' | decode(repeat('ab', 32), 'hex') | 'ACCEPTED' | now() - interval '2 days' | now() - interval '1 day' | now() | NULL | USER | closed_time",
            "'cancelled.nobody' | decode(repeat('ab', 32), 'hex') | 'CANCELLED' | now() | now() + interval '1 day' | now() | NULL | NULL | cancelled",
            "'expired.early' | decode(repeat('ab', 32), 'hex') | 'EXPIRED' | now() | now() + interval '1 day' | now() | NULL | NULL | closed_time",
            "'closed.before' | decode(repeat('ab', 32), 'hex') | 'EXPIRED' | now() - interval '1 day' | now() - interval '1 hour' | now() - interval '2 days' | NULL | NULL | closed_time",
            "'open.cancelled.by' | decode(repeat('ab', 32), 'hex') | 'OPEN' | now() | now() + interval '1 day' | NULL | ADMIN | NULL | cancelled",
            "'open.user' | decode(repeat('ab', 32), 'hex') | 'OPEN' | now() | now() + interval '1 day' | NULL | NULL | USER | accepted"})
    void constraintsRefuseRowsTheServiceNeverWrites(String username, String hash, String status, String created, String expires,
                                                    String closed, String cancelledBy, String user, String constraint) {
        String userValue = "USER".equals(user) ? "'" + merchantUser + "'" : user;
        String cancelledValue = "ADMIN".equals(cancelledBy) ? "'" + admin + "'" : cancelledBy;
        assertThatThrownBy(() -> sql.update("INSERT INTO merchant_user_invitations (id, username, code_hash, status, invited_by, "
                + "created_at, expires_at, closed_at, cancelled_by, user_id) VALUES (gen_random_uuid(), " + username + ", " + hash
                + ", " + status + ", '" + admin + "', " + created + ", " + expires + ", " + closed + ", " + cancelledValue + ", "
                + userValue + ")")).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_merchant_user_invitations_" + constraint + "\"");
    }

    @Test
    void oneOpenInvitationPerUsernameAndOneInvitationPerAccount() {
        UUID first = open("one.open");
        assertThatThrownBy(() -> open("one.open")).isInstanceOf(DataIntegrityViolationException.class);
        sql.update("UPDATE merchant_user_invitations SET status = 'CANCELLED', cancelled_by = ?, closed_at = now() WHERE id = ?", admin, first);
        UUID second = open("one.open");
        sql.update("UPDATE merchant_user_invitations SET status = 'ACCEPTED', user_id = ?, closed_at = now() WHERE id = ?", merchantUser, second);
        UUID third = open("another.one");
        assertThatThrownBy(() -> sql.update("UPDATE merchant_user_invitations SET status = 'ACCEPTED', user_id = ?, closed_at = now() "
                + "WHERE id = ?", merchantUser, third)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void twoInvitationsNeverShareACode() {
        UUID first = open("first.code");
        assertThatThrownBy(() -> sql.update("""
                INSERT INTO merchant_user_invitations (id, username, code_hash, status, invited_by, created_at, expires_at)
                SELECT gen_random_uuid(), 'second.code', code_hash, 'OPEN', invited_by, created_at, expires_at
                  FROM merchant_user_invitations WHERE id = ?
                """, first)).isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("uk_merchant_user_invitations_code");
    }
}
