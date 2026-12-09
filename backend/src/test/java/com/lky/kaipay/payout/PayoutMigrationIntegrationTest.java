package com.lky.kaipay.payout;

import com.lky.kaipay.AbstractPostgresIntegrationTest;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Upgrades a disposable V11 schema with retained financial rows and checks the V12 constraints. */
class PayoutMigrationIntegrationTest extends AbstractPostgresIntegrationTest {

    private static final UUID MERCHANT = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID CUSTOMER = UUID.fromString("22222222-2222-2222-2222-222222222221");

    @Test
    void v12AddsOnlyEmptyPayoutTablesAndTheirConstraintsHold() {
        String schema = "payout_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var sql = new JdbcTemplate(source);
        try {
            Flyway.configure().dataSource(source).schemas(schema).target("11").load().migrate();
            UUID payment = UUID.randomUUID();
            UUID account = UUID.randomUUID();
            UUID capture = journal(sql, schema, "PAYMENT_CAPTURE", payment);
            sql.update("INSERT INTO " + schema + ".payments(id,merchant_id,customer_id,amount_cents,currency,status,idempotency_key,gateway_reference) "
                    + "VALUES (?,?,?,10000,'MYR','CAPTURED',?,'AUTH-RETAINED')", payment, MERCHANT, CUSTOMER, payment.toString());
            sql.update("INSERT INTO " + schema + ".accounts(id,merchant_id,account_number,account_name,account_type,currency) "
                    + "VALUES (?,?,'2000-RETAINED','Retained liability','LIABILITY','MYR')", account, MERCHANT);
            sql.update("INSERT INTO " + schema + ".ledger_entries(journal_id,account_id,entry_type,amount_cents,currency) "
                    + "VALUES (?,?,'CREDIT',9680,'MYR')", capture, account);

            List<String> beforeTables = tables(sql, schema);
            Map<String, String> before = snapshot(sql, schema, beforeTables);
            var flyway = Flyway.configure().dataSource(source).schemas(schema).target("12").load();
            assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
            flyway.validate();
            assertThat(tables(sql, schema)).containsExactlyInAnyOrderElementsOf(
                    Stream.concat(beforeTables.stream(), Stream.of("payouts", "payout_items")).toList());
            assertThat(snapshot(sql, schema, beforeTables)).isEqualTo(before);
            assertThat(sql.queryForObject("SELECT count(*) FROM " + schema + ".payouts", Integer.class)).isZero();

            UUID create = journal(sql, schema, "SETTLEMENT", UUID.randomUUID());
            UUID payout = UUID.randomUUID();
            insertPayout(sql, schema, payout, "2026-12-08T16:00:00Z", 9680, "PENDING", create, null, null, false);
            insertItem(sql, schema, payout, MERCHANT, capture, 9680);

            UUID other = journal(sql, schema, "SETTLEMENT", UUID.randomUUID());
            // Same merchant and cutoff.
            rejects(() -> insertPayout(sql, schema, UUID.randomUUID(), "2026-12-08T16:00:00Z", 1, "PENDING", other, null, null, false));
            // Zero or negative amount, non-MYR, unknown status.
            rejects(() -> insertPayout(sql, schema, UUID.randomUUID(), "2026-12-07T16:00:00Z", 0, "PENDING", other, null, null, false));
            rejects(() -> insertPayout(sql, schema, UUID.randomUUID(), "2026-12-07T16:00:00Z", -1, "PENDING", other, null, null, false));
            rejects(() -> sql.update("INSERT INTO " + schema + ".payouts(id,merchant_id,cutoff,amount_cents,currency,status,item_count,create_journal_id) "
                    + "VALUES (?,?,'2026-12-07T16:00:00Z',1,'USD','PENDING',1,?)", UUID.randomUUID(), MERCHANT, other));
            rejects(() -> insertPayout(sql, schema, UUID.randomUUID(), "2026-12-07T16:00:00Z", 1, "SETTLED", other, null, null, false));
            // The status decides which terminal journal exists.
            rejects(() -> insertPayout(sql, schema, UUID.randomUUID(), "2026-12-07T16:00:00Z", 1, "PAID", other, null, null, true));
            rejects(() -> insertPayout(sql, schema, UUID.randomUUID(), "2026-12-07T16:00:00Z", 1, "PENDING", other, other, null, false));
            rejects(() -> insertPayout(sql, schema, UUID.randomUUID(), "2026-12-07T16:00:00Z", 1, "FAILED", other, null, null, true));
            UUID paid = journal(sql, schema, "SETTLEMENT", UUID.randomUUID());
            UUID failed = journal(sql, schema, "SETTLEMENT", UUID.randomUUID());
            rejects(() -> insertPayout(sql, schema, UUID.randomUUID(), "2026-12-07T16:00:00Z", 1, "PAID", other, paid, failed, true));
            // A terminal journal is never the create journal.
            rejects(() -> insertPayout(sql, schema, UUID.randomUUID(), "2026-12-07T16:00:00Z", 1, "PAID", other, other, null, true));
            rejects(() -> insertPayout(sql, schema, UUID.randomUUID(), "2026-12-07T16:00:00Z", 1, "FAILED", other, null, other, true));
            // One create journal per payout.
            rejects(() -> insertPayout(sql, schema, UUID.randomUUID(), "2026-12-07T16:00:00Z", 1, "PENDING", create, null, null, false));
            // A journal is paid out at most once; items are non-zero and belong to the payout's merchant.
            UUID second = UUID.randomUUID();
            insertPayout(sql, schema, second, "2026-12-07T16:00:00Z", 1, "PENDING", other, null, null, false);
            rejects(() -> insertItem(sql, schema, second, MERCHANT, capture, 1));
            rejects(() -> insertItem(sql, schema, second, MERCHANT, journal(sql, schema, "PAYMENT_REFUND", UUID.randomUUID()), 0));
            rejects(() -> insertItem(sql, schema, second, UUID.fromString("33333333-3333-3333-3333-333333333333"),
                    journal(sql, schema, "PAYMENT_REFUND", UUID.randomUUID()), -1));
            rejects(() -> sql.update("INSERT INTO " + schema + ".payout_items(id,payout_id,merchant_id,journal_id,amount_cents,source_type,posted_at) "
                    + "VALUES (?,?,?,?,5,'ADJUSTMENT',NOW())", UUID.randomUUID(), second, MERCHANT, journal(sql, schema, "PAYMENT_REFUND", UUID.randomUUID())));
            // A valid completion.
            assertThat(sql.update("UPDATE " + schema + ".payouts SET status='PAID', paid_journal_id=?, completed_at=NOW() WHERE id=?",
                    paid, payout)).isEqualTo(1);
            assertThat(snapshot(sql, schema, beforeTables).get("payments")).isEqualTo(before.get("payments"));
        } finally {
            sql.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private static void rejects(Runnable insert) {
        assertThatThrownBy(insert::run).isInstanceOf(DataIntegrityViolationException.class);
    }

    private static UUID journal(JdbcTemplate sql, String schema, String sourceType, UUID sourceId) {
        UUID id = UUID.randomUUID();
        sql.update("INSERT INTO " + schema + ".journals(id,journal_number,source_type,source_id,event_id,merchant_id,description) "
                + "VALUES (?,?,?,?,?,?,'Synthetic journal')", id, "JNL-" + id, sourceType, sourceId.toString(), UUID.randomUUID(), MERCHANT);
        return id;
    }

    private static void insertPayout(JdbcTemplate sql, String schema, UUID id, String cutoff, long amount, String status,
                                     UUID create, UUID paid, UUID failed, boolean completed) {
        sql.update("INSERT INTO " + schema + ".payouts(id,merchant_id,cutoff,amount_cents,currency,status,item_count,"
                        + "create_journal_id,paid_journal_id,failed_journal_id,completed_at) VALUES (?,?,?::timestamptz,?,'MYR',?,1,?,?,?,"
                        + (completed ? "NOW()" : "NULL") + ")",
                id, MERCHANT, cutoff, amount, status, create, paid, failed);
    }

    private static void insertItem(JdbcTemplate sql, String schema, UUID payout, UUID merchant, UUID journal, long amount) {
        sql.update("INSERT INTO " + schema + ".payout_items(id,payout_id,merchant_id,journal_id,amount_cents,source_type,posted_at) "
                + "VALUES (?,?,?,?,?,'PAYMENT_CAPTURE',NOW())", UUID.randomUUID(), payout, merchant, journal, amount);
    }

    private static List<String> tables(JdbcTemplate sql, String schema) {
        return sql.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema=? AND table_type='BASE TABLE' "
                + "AND table_name<>'flyway_schema_history' ORDER BY table_name", String.class, schema);
    }

    private static Map<String, String> snapshot(JdbcTemplate sql, String schema, List<String> tables) {
        var result = new TreeMap<String, String>();
        for (String table : tables) {
            result.put(table, sql.queryForObject("SELECT COALESCE(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text),'[]'::jsonb)::text FROM "
                    + schema + "." + table + " t", String.class));
        }
        return result;
    }
}
