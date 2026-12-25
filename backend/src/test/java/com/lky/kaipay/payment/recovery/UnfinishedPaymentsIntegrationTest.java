package com.lky.kaipay.payment.recovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.AbstractPostgresIntegrationTest;
import com.lky.kaipay.payment.recovery.UnfinishedPayments.Next;
import com.lky.kaipay.payment.recovery.UnfinishedPayments.UnfinishedPayment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** The list of unfinished payments, and that it promises exactly what the job does. */
class UnfinishedPaymentsIntegrationTest extends AbstractPostgresIntegrationTest {
    private static final int MINUTE = 60, HOUR = 60 * MINUTE, DAY = 24 * HOUR;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper mapper;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private TestRestTemplate http;

    private final UUID merchant = UUID.randomUUID();
    private final UUID customer = UUID.randomUUID();

    @BeforeEach void prepare() {
        // The list shows the whole database, also what another suite left behind.
        jdbc.update("DELETE FROM payment_event_resends");
        jdbc.update("DELETE FROM payment_events_outbox");
        jdbc.update("UPDATE payments SET status = 'FAILED' WHERE status IN ('CREATED', 'PROCESSING')");
        jdbc.update("INSERT INTO merchants(id,name,api_key_hash,status) VALUES (?,'Unfinished payments test',?,'ACTIVE')", merchant, merchant.toString());
        jdbc.update("INSERT INTO customers(id,merchant_id,email,full_name) VALUES (?,?,'unfinished@example.test','Unfinished')", customer, merchant);
    }

    @AfterEach void clean() {
        jdbc.update("DELETE FROM payment_event_resends");
        jdbc.update("DELETE FROM payment_events_outbox");
        jdbc.update("DELETE FROM simulated_authorization_operations WHERE merchant_id = ?", merchant);
        for (String table : List.of("payments", "customers", "demo_merchant_memberships")) jdbc.update("DELETE FROM " + table + " WHERE merchant_id = ?", merchant);
        jdbc.update("DELETE FROM merchants WHERE id = ?", merchant);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            // state, answer, asked, currency, age, event, sent ago, sent again, what happens next, when (seconds from now)
            "CREATED,NONE,0,MYR,3600,PENDING,-,0,IN_OUTBOX,-",
            "CREATED,NONE,0,MYR,3600,PUBLISHED,60,0,SEND_AGAIN,540",
            "CREATED,NONE,0,MYR,3600,PUBLISHED,700,0,SEND_AGAIN,-100",
            "PROCESSING,UNRESOLVED,2,MYR,7200,PUBLISHED,600,1,SEND_AGAIN,3000",
            "PROCESSING,APPROVED,1,MYR,2592000,PUBLISHED,3600,2,SEND_AGAIN,18000",
            "PROCESSING,DECLINED,1,USD,2592000,PUBLISHED,3600,2,SEND_AGAIN,18000",
            "PROCESSING,REJECTED_NO_ACCEPTANCE,1,MYR,2592000,PUBLISHED,60,0,SEND_AGAIN,540",
            "PROCESSING,UNRESOLVED,3,MYR,3600,PUBLISHED,60,0,NO_ANSWER,-",
            "CREATED,NONE,0,MYR,90000,PUBLISHED,60,0,TOO_OLD,-",
            // A higher setting would not help
            "CREATED,NONE,0,MYR,90000,PUBLISHED,60,3,TOO_OLD,-",
            // Not too old yet, but it will be when its turn comes
            "PROCESSING,UNRESOLVED,1,MYR,72000,PUBLISHED,3600,2,TOO_OLD,-",
            "PROCESSING,APPROVED,1,MYR,3600,PUBLISHED,60,3,USED_UP,-",
            "PROCESSING,NONE,0,MYR,3600,PUBLISHED,60,0,UNCLEAR_RECORD,-",
            "CREATED,APPROVED,1,MYR,3600,PUBLISHED,60,0,UNCLEAR_RECORD,-",
            "CREATED,NONE,0,USD,3600,PUBLISHED,60,0,UNCLEAR_RECORD,-",
            "CREATED,NONE,0,MYR,3600,QUARANTINED,-,0,NO_EVENT,-",
            "CREATED,NONE,0,MYR,3600,-,-,0,NO_EVENT,-",
            // Only a change by hand leaves an event without the time it was sent
            "CREATED,NONE,0,MYR,3600,PUBLISHED,-,0,NO_EVENT,-",
    })
    void itSaysWhatIsKnownAndWhatHappensNext(String status, String answer, int asked, String currency, int age, String event, Integer sentAgo, int sentAgain,
                                             Next next, Integer inSeconds) {
        UUID payment = unfinished(status, answer, asked, currency, age, event, sentAgo, sentAgain);
        Instant now = now();
        assertThat(new UnfinishedPayments(jdbc, 3).list(PageRequest.of(0, 10))).singleElement().satisfies(it -> {
            assertThat(it).returns(payment, UnfinishedPayment::paymentId).returns(merchant, UnfinishedPayment::merchantId).returns(status, UnfinishedPayment::status)
                    .returns(answer, UnfinishedPayment::answer).returns(asked, UnfinishedPayment::timesAsked).returns(sentAgain, UnfinishedPayment::timesSentAgain)
                    .returns(next, UnfinishedPayment::next);
            near(it.createdAt(), now, -age);
            near(it.sentAgainAt(), now, sentAgain == 0 ? null : Integer.valueOf(-sentAgo));
            near(it.nextAt(), now, inSeconds);
        });
        assertThat(new UnfinishedPayments(jdbc, 0).list(PageRequest.of(0, 10))).singleElement()
                .as("with the setting 0")
                .returns(Set.of(Next.SEND_AGAIN, Next.USED_UP).contains(next) || next == Next.TOO_OLD && age < DAY ? Next.SWITCHED_OFF : next, UnfinishedPayment::next);
    }

    /**
     * Every combination, at the moments when something becomes due. Time passes by moving all times back. PostgreSQL's
     * now() stands still within the transaction, so nothing becomes due in between, and all of it is undone.
     */
    @ParameterizedTest @ValueSource(ints = {0, 1, 3, 4})
    void theJobDoesWhatTheListSays(int maxResends) {
        var list = new UnfinishedPayments(jdbc, maxResends);
        var job = new PaymentRecovery(jdbc, maxResends);
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            everyCombination();
            var now = now();
            var before = list.list(PageRequest.of(0, 10_000)).getContent();
            assertThat(before).hasSize(5376);
            var moments = before.stream().filter(it -> it.nextAt() != null && it.nextAt().isAfter(now))
                    .map(it -> it.nextAt().getEpochSecond() - now.getEpochSecond() + 2).collect(Collectors.toCollection(TreeSet::new));
            moments.addAll(List.of(0L, 10L * DAY));
            assertThat(moments).as("at least one in the future, unless it is switched off").hasSizeGreaterThan(maxResends == 0 ? 1 : 2);
            for (long passed : moments) {
                jdbc.execute("SAVEPOINT before_this_moment");
                for (String change : List.of("payments SET created_at = created_at", "payment_events_outbox SET published_at = published_at")) {
                    jdbc.update("UPDATE " + change + " - make_interval(secs => ?)", passed);
                }
                var promised = list.list(PageRequest.of(0, 10_000)).stream().filter(it -> it.next() == Next.SEND_AGAIN && it.nextAt().isBefore(now))
                        .map(UnfinishedPayment::paymentId).collect(Collectors.toSet());
                var promisedAtFirst = before.stream().filter(it -> it.next() == Next.SEND_AGAIN && it.nextAt().getEpochSecond() - now.getEpochSecond() + 2 == passed)
                        .map(UnfinishedPayment::paymentId).toList();
                long known = jdbc.queryForObject("SELECT count(*) FROM payment_event_resends", Long.class);
                long sent = 0;
                for (int round; (round = job.sendAgain()) > 0; ) sent += round;
                assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_event_resends", Long.class) - known).isEqualTo(sent);
                var pending = new ArrayList<>(jdbc.queryForList("SELECT payment_id FROM payment_event_resends r JOIN payment_events_outbox o ON o.id = r.outbox_id "
                        + "WHERE o.status = 'PENDING' AND o.next_attempt_at IS NOT NULL AND r.number = (SELECT max(number) FROM payment_event_resends m WHERE m.outbox_id = o.id)", UUID.class));
                assertThat(pending).as("after %s seconds", passed).containsExactlyInAnyOrderElementsOf(promised);
                assertThat(promised).as("the time that the list gave before").containsAll(promisedAtFirst);
                assertThat(promised).as("never what the list had given up").doesNotContainAnyElementsOf(before.stream()
                        .filter(it -> it.next() != Next.SEND_AGAIN).map(UnfinishedPayment::paymentId).toList());
                jdbc.execute("ROLLBACK TO SAVEPOINT before_this_moment");
            }
        });
    }

    @Test void theOldestComeFirstAndFinishedOnesAreLeftOut() throws Exception {
        UUID second = unfinished("CREATED", "NONE", 0, "MYR", 2 * HOUR, "PUBLISHED", MINUTE, 0);
        UUID first = unfinished("PROCESSING", "UNRESOLVED", 3, "MYR", 3 * HOUR, "PUBLISHED", MINUTE, 0);
        UUID third = unfinished("CREATED", "NONE", 0, "MYR", HOUR, "PENDING", null, 0);
        unfinished("AUTHORIZED", "APPROVED", 1, "MYR", 4 * HOUR, "PUBLISHED", MINUTE, 0);
        // A defect could leave two events for one payment. It is still one payment.
        jdbc.update("INSERT INTO payment_events_outbox SELECT gen_random_uuid(), aggregate_type, aggregate_id, event_type, payload, headers, status, retry_count, "
                + "last_error, created_at, published_at FROM payment_events_outbox WHERE aggregate_id = ?", second.toString());

        var page = data("?size=2", security().adminHeaders());
        assertThat(page.path("totalElements").asInt()).isEqualTo(3);
        assertThat(page.path("content")).extracting(it -> UUID.fromString(it.path("paymentId").asText())).containsExactly(first, second);
        assertThat(data("?size=2&page=1", security().adminHeaders()).path("content")).extracting(it -> UUID.fromString(it.path("paymentId").asText())).containsExactly(third);

        var item = page.path("content").get(0);
        assertThat(item.fieldNames()).toIterable().as("no amount and no customer").containsExactlyInAnyOrder("paymentId", "merchantId", "status", "createdAt", "answer",
                "timesAsked", "timesSentAgain", "sentAgainAt", "next", "nextAt");
        assertThat(item.path("next").asText()).isEqualTo("NO_ANSWER");
        assertThat(Instant.parse(item.path("createdAt").asText())).isBefore(Instant.now().minusSeconds(2 * HOUR));
    }

    @Test void onlyAdministratorsSeeIt() {
        assertThat(get("", security().merchantHeaders(merchant)).getStatusCode().value()).isEqualTo(403);
        assertThat(get("", new HttpHeaders()).getStatusCode().value()).isEqualTo(401);
        for (HttpMethod method : List.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.DELETE)) {
            assertThat(http.exchange("/v1/events/unfinished", method, new HttpEntity<>(security().adminHeaders()), String.class).getStatusCode().value()).isEqualTo(403);
        }
    }

    // --- helpers

    private UUID unfinished(String status, String answer, int asked, String currency, int age, String event, Integer sentAgo, int sentAgain) {
        UUID payment = UUID.randomUUID(), outbox = UUID.randomUUID();
        matrix("(SELECT '" + payment + "'::uuid AS payment, '" + outbox + "'::uuid AS outbox, '" + status + "' AS status, '" + answer + "' AS answer, " + asked + " AS asked, '"
                + currency + "' AS currency, " + age + " AS age, " + (event == null ? "NULL::text" : "'" + event + "'") + " AS event, " + sentAgo + "::int AS sent_ago, " + sentAgain + " AS again)");
        return payment;
    }

    private void everyCombination() {
        jdbc.execute("CREATE TEMP TABLE combination ON COMMIT DROP AS SELECT gen_random_uuid() AS payment, gen_random_uuid() AS outbox, * FROM "
                + "(VALUES ('CREATED'), ('PROCESSING')) s(status), (VALUES ('NONE', 0), ('UNRESOLVED', 0), ('UNRESOLVED', 2), ('UNRESOLVED', 3), ('APPROVED', 1), "
                + "('DECLINED', 1), ('REJECTED_NO_ACCEPTANCE', 1)) a(answer, asked), "
                + "(VALUES ('MYR'), ('USD')) c(currency), (VALUES (28800), (85920), (90000)) g(age), (VALUES ('PUBLISHED'), ('PENDING'), ('QUARANTINED'), (NULL)) e(event), "
                + "(VALUES (300), (1800), (7200), (25200)) t(sent_ago), (VALUES (0), (1), (2), (3)) n(again)");
        matrix("combination");
        // PostgreSQL can't see uncommitted rows in the background. It would plan for empty tables, which takes minutes.
        jdbc.execute("ANALYZE payments, simulated_authorization_operations, payment_events_outbox, payment_event_resends");
    }

    /** Writes payments as a failure leaves them. The times count back from the database's clock, in seconds. */
    private void matrix(String source) {
        jdbc.update("INSERT INTO payments(id,merchant_id,customer_id,amount_cents,currency,status,idempotency_key,created_at) "
                + "SELECT payment, ?, ?, 5000, currency, status, payment::text, now() - make_interval(secs => age) FROM " + source + " x", merchant, customer);
        jdbc.update("INSERT INTO simulated_authorization_operations(payment_id,namespace,contract_version,merchant_id,amount_cents,currency,disposition,evaluation_count,"
                + "authorization_code,decline_code,decline_message,failure_code,failure_message,result_at) SELECT payment, 'kaipay-sim-auth-v1', 1, ?, 5000, currency, answer, asked, "
                + "CASE answer WHEN 'APPROVED' THEN 'AUTH-' || left(payment::text, 8) END, CASE answer WHEN 'DECLINED' THEN 'INSUFFICIENT_FUNDS' END, "
                + "CASE answer WHEN 'DECLINED' THEN 'Simulated card decline: insufficient funds' END, CASE answer WHEN 'REJECTED_NO_ACCEPTANCE' THEN 'SIMULATED_NO_ACCEPTANCE' END, "
                + "CASE answer WHEN 'REJECTED_NO_ACCEPTANCE' THEN 'Simulated fatal non-retryable acquirer error' END, CASE WHEN answer <> 'UNRESOLVED' THEN now() END FROM " + source
                + " x WHERE answer <> 'NONE'", merchant);
        jdbc.update("INSERT INTO payment_events_outbox(id,aggregate_type,aggregate_id,event_type,payload,status,created_at,published_at) "
                + "SELECT outbox, 'PAYMENT', payment::text, 'PaymentInitiatedEvent', '{}'::jsonb, event, now() - make_interval(secs => age), "
                + "now() - make_interval(secs => sent_ago) FROM " + source + " x WHERE event IS NOT NULL");
        jdbc.update("INSERT INTO payment_event_resends SELECT outbox, number, payment, 'CREATED', 'NONE', now() - interval '30 days', "
                + "now() - make_interval(secs => sent_ago) - make_interval(days => again - number) FROM " + source + " x, generate_series(1, again) number WHERE event IS NOT NULL");
    }

    private Instant now() { return jdbc.queryForObject("SELECT now()", java.time.OffsetDateTime.class).toInstant(); }

    private static void near(Instant actual, Instant now, Integer seconds) {
        if (seconds == null) assertThat(actual).isNull();
        else assertThat(actual).isBetween(now.plusSeconds(seconds - 10), now.plusSeconds(seconds + 10));
    }

    private org.springframework.http.ResponseEntity<String> get(String query, HttpHeaders headers) {
        return http.exchange("/v1/events/unfinished" + query, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }
    private JsonNode data(String query, HttpHeaders headers) throws Exception {
        var response = get(query, headers);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        return mapper.readTree(response.getBody()).path("data");
    }
}
