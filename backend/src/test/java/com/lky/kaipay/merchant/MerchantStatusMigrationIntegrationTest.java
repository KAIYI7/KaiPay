package com.lky.kaipay.merchant;

import com.lky.kaipay.AbstractPostgresIntegrationTest;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Upgrades a disposable V12 schema with retained merchants. */
class MerchantStatusMigrationIntegrationTest extends AbstractPostgresIntegrationTest {

    private record Upgrade(JdbcTemplate sql, String schema, Flyway flyway) {
        String merchants() {
            return sql.queryForObject("SELECT jsonb_agg(to_jsonb(m) ORDER BY m.id)::text FROM " + schema + ".merchants m", String.class);
        }

        int insertMerchant(String name, String hash, String status) {
            return sql.update("INSERT INTO " + schema + ".merchants(name,api_key_hash,status) VALUES (?,?,?)", name, hash, status);
        }
    }

    private static void withV12Schema(Consumer<Upgrade> test) {
        String schema = "merchant_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var sql = new JdbcTemplate(source);
        try {
            Flyway.configure().dataSource(source).schemas(schema).target("12").load().migrate();
            test.accept(new Upgrade(sql, schema, Flyway.configure().dataSource(source).schemas(schema).target("13").load()));
        } finally {
            sql.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void v13KeepsEveryMerchantAndInventsNoHistory() {
        withV12Schema(upgrade -> {
            upgrade.insertMerchant("Retained suspended", "retained-1", "SUSPENDED");
            upgrade.insertMerchant("Retained inactive", "retained-2", "INACTIVE");
            String before = upgrade.merchants();

            assertThat(upgrade.flyway().migrate().migrationsExecuted).isEqualTo(1);
            upgrade.flyway().validate();

            assertThat(upgrade.merchants()).isEqualTo(before);
            assertThat(upgrade.sql().queryForObject("SELECT count(*) FROM " + upgrade.schema() + ".merchant_status_events", Long.class))
                    .isZero();
            // The legacy hash is now optional, and still unique when present.
            assertThat(upgrade.insertMerchant("No hash 1", null, "ACTIVE")).isEqualTo(1);
            assertThat(upgrade.insertMerchant("No hash 2", null, "ACTIVE")).isEqualTo(1);
            assertThatThrownBy(() -> upgrade.insertMerchant("Same hash", "retained-1", "ACTIVE"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> upgrade.insertMerchant("Unknown status", null, "TERMINATED"))
                    .isInstanceOf(DataIntegrityViolationException.class);
        });
    }

    @Test
    void v13RefusesARetainedMerchantWithAnUnknownStatusAndChangesNothing() {
        withV12Schema(upgrade -> {
            upgrade.insertMerchant("Unknown retained", "retained-3", "CLOSED");
            String before = upgrade.merchants();
            assertThatThrownBy(() -> upgrade.flyway().migrate()).isInstanceOf(FlywayException.class)
                    .hasMessageContaining("ck_merchants_status");
            assertThat(upgrade.merchants()).isEqualTo(before);
            assertThat(upgrade.sql().queryForObject("SELECT to_regclass(?) IS NULL", Boolean.class,
                    upgrade.schema() + ".merchant_status_events")).isTrue();
        });
    }
}
