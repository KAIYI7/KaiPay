package com.lky.kaipay.onboarding;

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

/** Upgrades a disposable V13 schema with retained rows, then tries direct SQL that the service would never write. */
class OnboardingMigrationIntegrationTest extends AbstractPostgresIntegrationTest {

    private static final List<String> RETAINED = List.of("merchants", "customers", "demo_users", "demo_merchant_memberships",
            "merchant_status_events", "payments");

    private final UUID user = UUID.randomUUID();
    private final UUID admin = UUID.randomUUID();
    private final UUID otherAdmin = UUID.randomUUID();
    private final UUID merchant = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private SingleConnectionDataSource source;
    private JdbcTemplate sql;
    private String schema;

    @BeforeEach
    void upgradeAnExistingDatabase() {
        schema = "onboarding_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        source = new SingleConnectionDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(), true);
        sql = new JdbcTemplate(source);
        flyway("13").migrate();
        sql.execute("SET search_path TO " + schema);
        for (UUID id : List.of(user, admin, otherAdmin)) {
            sql.update("INSERT INTO demo_users (id, username, password_hash, role) VALUES (?, ?, 'synthetic-hash-fixture', ?)", id, id.toString(),
                    id.equals(user) ? "MERCHANT" : "ADMIN");
        }
        sql.update("INSERT INTO demo_merchant_memberships VALUES (?, ?)", user, merchant);
        sql.update("INSERT INTO merchant_status_events (merchant_id, to_status, actor, reason_code) VALUES (?, 'ACTIVE', 'operator', 'TEST')", merchant);
        Map<String, String> before = retained();

        assertThat(flyway("14").migrate().migrationsExecuted).isEqualTo(1);
        flyway("14").validate();
        sql.execute("SET search_path TO " + schema);

        assertThat(retained()).as("V14 changes no existing row").isEqualTo(before);
        assertThat(sql.queryForObject("SELECT count(*) FROM merchant_applications", Long.class)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM merchant_application_events", Long.class)).isZero();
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
            rows.put(table, sql.queryForObject("SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text), '[]')::text FROM " + table + " t", String.class));
        }
        return rows;
    }

    private UUID application(String status, String check, String reason, UUID recommendedBy, UUID approvedBy, UUID createdMerchant) {
        UUID id = UUID.randomUUID();
        sql.update("INSERT INTO merchant_applications (id, applicant_user_id, status, version, legal_name, business_type, registration_number,"
                + " contact_email, description, registry_check, reason_code, recommended_by, approved_by, merchant_id)"
                + " VALUES (?, ?, ?, 1, 'Kedai', 'RETAIL', 'SIM-12345678', 'x@example.com', 'x', ?, ?, ?, ?, ?)",
                id, user, status, check, reason, recommendedBy, approvedBy, createdMerchant);
        return id;
    }

    private void event(UUID application, int version, String from, String to, String reason, String check) {
        sql.update("INSERT INTO merchant_application_events (application_id, version, from_status, to_status, actor_user_id, reason_code, registry_check)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?)", application, version, from, to, admin, reason, check);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {"SUBMITTED,MATCH,-,-,-,-", "IN_REVIEW,NOT_FOUND,-,-,-,-", "PENDING_APPROVAL,MATCH,-,A,-,-",
            "CHANGES_REQUESTED,MATCH,LEGAL_NAME_UNCLEAR,-,-,-", "REJECTED,MATCH,BUSINESS_NOT_SUPPORTED,-,-,-", "WITHDRAWN,MATCH,-,-,-,-",
            "APPROVED,MATCH,-,A,B,M", "APPROVED,NOT_FOUND,REGISTRATION_CONFIRMED_MANUALLY,A,B,M"})
    void everyStateTheServiceWritesIsAccepted(String status, String check, String reason, String recommender, String approver, String created) {
        assertThat(application(status, check, reason, person(recommender), person(approver), created == null ? null : merchant)).isNotNull();
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "UNKNOWN,MATCH,-,-,-,-,ck_merchant_applications_status",
            "SUBMITTED,UNKNOWN,-,-,-,-,ck_merchant_applications_registry",
            "REJECTED,MATCH,lower case,-,-,-,ck_merchant_applications_reason",
            // A decision without its reason, or a reason without its decision.
            "CHANGES_REQUESTED,MATCH,-,-,-,-,ck_merchant_applications_reason_present",
            "REJECTED,MATCH,-,-,-,-,ck_merchant_applications_reason_present",
            "SUBMITTED,MATCH,OTHER,-,-,-,ck_merchant_applications_reason_present",
            "APPROVED,NOT_FOUND,-,A,B,M,ck_merchant_applications_reason_present",
            "APPROVED,MATCH,NAME_VARIATION_ACCEPTED,A,B,M,ck_merchant_applications_reason_present",
            // An approval needs two different people and its merchant; nothing else may have them.
            "APPROVED,MATCH,-,A,A,M,ck_merchant_applications_four_eyes",
            "APPROVED,MATCH,-,-,B,M,ck_merchant_applications_recommended",
            "APPROVED,MATCH,-,A,-,M,ck_merchant_applications_approved",
            "APPROVED,MATCH,-,A,B,-,ck_merchant_applications_activated",
            "PENDING_APPROVAL,MATCH,-,-,-,-,ck_merchant_applications_recommended",
            "PENDING_APPROVAL,MATCH,-,A,B,-,ck_merchant_applications_approved",
            "PENDING_APPROVAL,MATCH,-,A,-,M,ck_merchant_applications_activated",
            "IN_REVIEW,MATCH,-,A,-,-,ck_merchant_applications_recommended"})
    void anInconsistentApplicationIsRefused(String status, String check, String reason, String recommender, String approver, String created, String constraint) {
        assertThatThrownBy(() -> application(status, check, reason, person(recommender), person(approver), created == null ? null : merchant))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("\"" + constraint + "\"");
    }

    private UUID person(String key) {
        return key == null ? null : key.equals("A") ? admin : otherAdmin;
    }

    @Test
    void aUserHasOneOpenApplicationAndAMerchantComesFromOneApplication() {
        application("APPROVED", "MATCH", null, admin, otherAdmin, merchant);
        assertThatThrownBy(() -> application("APPROVED", "MATCH", null, admin, otherAdmin, merchant))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("uk_merchant_applications_merchant");
        application("WITHDRAWN", "MATCH", null, null, null, null);
        application("REJECTED", "MATCH", "BUSINESS_NOT_SUPPORTED", null, null, null);
        application("CHANGES_REQUESTED", "MATCH", "LEGAL_NAME_UNCLEAR", null, null, null);
        for (String open : List.of("SUBMITTED", "IN_REVIEW")) {
            assertThatThrownBy(() -> application(open, "MATCH", null, null, null, null))
                    .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ux_merchant_applications_open");
        }
    }

    @ParameterizedTest
    @CsvSource({"version = 0,ck_merchant_applications_version", "registration_number = '202301012345',ck_merchant_applications_registration",
            "business_type = 'UNKNOWN',ck_merchant_applications_business_type"})
    void anUnusableValueIsRefused(String change, String constraint) {
        UUID id = application("SUBMITTED", "MATCH", null, null, null, null);
        assertThatThrownBy(() -> sql.update("UPDATE merchant_applications SET " + change + " WHERE id = ?", id))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("\"" + constraint + "\"");
    }

    @Test
    void theHistoryAcceptsOnlyTheStateMapOneEventPerVersionAndNoEdit() {
        UUID id = application("SUBMITTED", "MATCH", null, null, null, null);
        event(id, 1, null, "SUBMITTED", null, "MATCH");
        List<String> statuses = List.of("SUBMITTED", "IN_REVIEW", "PENDING_APPROVAL", "CHANGES_REQUESTED", "APPROVED", "REJECTED", "WITHDRAWN");
        int accepted = 0;
        for (String from : statuses) {
            for (String to : statuses) {
                String reason = List.of("CHANGES_REQUESTED", "REJECTED").contains(to) ? "TEST" : null;
                int version = 2 + accepted;
                if (com.lky.kaipay.onboarding.domain.ApplicationStatus.valueOf(from)
                        .canTransitionTo(com.lky.kaipay.onboarding.domain.ApplicationStatus.valueOf(to))) {
                    event(id, version, from, to, reason, to.equals("SUBMITTED") ? "MATCH" : null);
                    accepted++;
                } else {
                    refusedEvent("ck_merchant_application_events_transition", id, version, from, to, reason, to.equals("SUBMITTED") ? "MATCH" : null);
                }
            }
        }
        assertThat(accepted).isEqualTo(12);
        refusedEvent("pk_merchant_application_events", id, 2, "SUBMITTED", "IN_REVIEW", null, null);
        refusedEvent("ck_merchant_application_events_transition", id, 1, null, "APPROVED", null, null);
        refusedEvent("ck_merchant_application_events_version", id, 99, null, "SUBMITTED", null, "MATCH");
        refusedEvent("ck_merchant_application_events_version", id, 1, "SUBMITTED", "IN_REVIEW", null, null);
        refusedEvent("ck_merchant_application_events_reason_present", id, 99, "SUBMITTED", "REJECTED", null, null);
        refusedEvent("ck_merchant_application_events_reason_present", id, 99, "SUBMITTED", "IN_REVIEW", "TEST", null);
        refusedEvent("ck_merchant_application_events_registry_present", id, 99, "CHANGES_REQUESTED", "SUBMITTED", null, null);
        refusedEvent("ck_merchant_application_events_registry_present", id, 99, "SUBMITTED", "IN_REVIEW", null, "MATCH");
        assertThatThrownBy(() -> sql.update("UPDATE merchant_application_events SET reason_code = 'OTHER'"))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("immutable");
    }

    private void refusedEvent(String constraint, UUID application, int version, String from, String to, String reason, String check) {
        assertThatThrownBy(() -> event(application, version, from, to, reason, check)).as(from + ">" + to)
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("\"" + constraint + "\"");
    }

    @Test
    void rowsThatTheHistoryNeedsCannotBeDeleted() {
        UUID id = application("APPROVED", "MATCH", null, admin, otherAdmin, merchant);
        event(id, 1, null, "SUBMITTED", null, "MATCH");
        sql.update("DELETE FROM demo_merchant_memberships");
        for (UUID person : List.of(user, admin, otherAdmin)) {
            assertThatThrownBy(() -> sql.update("DELETE FROM demo_users WHERE id = ?", person)).isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThatThrownBy(() -> sql.update("DELETE FROM merchant_applications WHERE id = ?", id)).isInstanceOf(DataIntegrityViolationException.class);
        sql.update("DELETE FROM merchant_status_events");
        sql.update("DELETE FROM customers WHERE merchant_id = ?", merchant);
        assertThatThrownBy(() -> sql.update("DELETE FROM merchants WHERE id = ?", merchant))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("fk_merchant_applications_merchant");
    }
}
