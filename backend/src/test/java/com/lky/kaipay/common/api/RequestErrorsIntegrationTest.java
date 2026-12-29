package com.lky.kaipay.common.api;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.customer.domain.Customer;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.payment.api.dto.CreatePaymentRequest;
import com.lky.kaipay.payment.service.IdempotencyService;
import com.lky.kaipay.payout.AbstractPayoutIntegrationTest;
import com.lky.kaipay.refund.api.dto.CreateRefundRequest;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** A caller's mistake or a lost race gets an answer that says so: not a 500, and no ERROR line in the log. */
class RequestErrorsIntegrationTest extends AbstractPayoutIntegrationTest {

    private static final String KEY_TAKEN = "This idempotency key is already taken: the request that used it first is still running "
            + "or has completed. Look for its result before you use a new key.";

    private static final String METADATA_LIMIT = "metadata may have at most 4096 bytes as JSON and at most 10 levels";

    private static final Logger ROOT = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);

    @Autowired private TestRestTemplate http;
    @Autowired private ObjectMapper mapper;
    @Autowired private EntityManager entities;
    @Autowired private IdempotencyService idempotency;
    @Autowired private DataSource dataSource;
    @Autowired private PlatformTransactionManager transactions;

    /** What the threads that answer requests log. Not read from the console, which other threads and test classes also use. */
    private final ListAppender<ILoggingEvent> requestLog = new ListAppender<>() {
        @Override
        protected void append(ILoggingEvent event) {
            if (Thread.currentThread().getName().contains("-exec-")) super.append(event);
        }
    };
    private Merchant merchant;
    private Customer customer;
    private HttpHeaders browser;

    @BeforeEach
    void signIn() {
        merchant = merchant("Request errors");
        customer = customerRepository.save(Customer.builder().merchant(merchant)
                .email(UUID.randomUUID() + "@example.com").fullName("Request Errors").build());
        browser = security().merchantHeaders(merchant.getId());
        browser.setContentType(MediaType.APPLICATION_JSON);
        requestLog.start();
        ROOT.addAppender(requestLog);
    }

    /** Deliveries reference refunds, so they go first. */
    @Override
    protected void cleanup() {
        jdbc.update("DELETE FROM merchant_webhook_deliveries");
        jdbc.update("DELETE FROM merchant_webhook_endpoints");
        super.cleanup();
    }

    @AfterEach
    void noRequestLoggedAnError() {
        ROOT.detachAppender(requestLog);
        assertThat(requestLog.list).isNotEmpty().noneMatch(event -> event.getLevel() == Level.ERROR);
    }

    /** With an endpoint, the webhook intent writes the capture; without one, the commit does. They fail differently. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theLaterOfTwoSimultaneousCapturesIsAConflict(boolean endpoint) throws Exception {
        captureUndated(merchant, 1000);
        if (endpoint) addEndpoint();
        UUID payment = authorized(merchant, 5000);
        String capture = "/v1/payments/" + payment + "/capture";

        var later = whileUncommitted(() -> paymentService.capturePayment(merchant.getId(), payment, "first"),
                () -> post(capture, "second", null));

        refused(later, 409, "CONCURRENT_REQUEST", "Another request changed this at the same moment. Check the result before you try again.");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM journals WHERE source_id = ?", Long.class, payment.toString())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_events_outbox WHERE aggregate_id = ?", Long.class, payment.toString())).isEqualTo(1);
        assertThat(successesLogged()).isEmpty();
        var again = post(capture, "second", null);
        assertThat(again.getStatusCode().value()).isEqualTo(200);
        assertThat(mapper.readTree(again.getBody()).path("data").path("status").asText()).isEqualTo("CAPTURED");
    }

    @Test
    void oneRefundKeyForTwoPaymentsAtTheSameMomentIsAConflict() throws Exception {
        UUID one = captureUndated(merchant, 5000);
        UUID other = captureUndated(merchant, 5000);
        addEndpoint();

        var later = whileUncommitted(() -> refundService.createRefund(merchant.getId(), one, "shared-key",
                        CreateRefundRequest.builder().amountCents(1000L).build()),
                () -> post("/v1/payments/" + other + "/refunds", "shared-key", Map.of("amountCents", 1000)));

        refused(later, 409, "CONCURRENT_REQUEST", KEY_TAKEN);
        assertThat(jdbc.queryForList("SELECT payment_id FROM refunds", UUID.class)).containsExactly(one);
        assertThat(jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, other)).isEqualTo("CAPTURED");
        assertThat(successesLogged()).isEmpty();
    }

    @Test
    void theLaterOfTwoSimultaneousPaymentsWithOneKeyIsAConflict() throws Exception {
        var request = CreatePaymentRequest.builder().amountCents(5000L).currency("MYR").customerId(customer.getId()).build();

        var later = whileUncommitted(() -> paymentService.createPayment(merchant.getId(), "shared-key", request), () -> pay("shared-key"));

        refused(later, 409, "CONCURRENT_REQUEST", KEY_TAKEN);
        assertThat(payments()).isEqualTo(1);
        assertThat(successesLogged()).isEmpty();
    }

    @Test
    void whatIsDoneIsLogged() throws Exception {
        String created = mapper.readTree(pay("logged").getBody()).path("data").path("id").asText();
        assertThat(successesLogged()).singleElement().asString().startsWith("Created payment " + created + " ");
        requestLog.list.clear();

        UUID payment = authorized(merchant, 5000);
        assertThat(post("/v1/payments/" + payment + "/capture", "logged", null).getStatusCode().value()).isEqualTo(200);

        assertThat(successesLogged()).satisfiesExactly(
                capture -> assertThat(capture).startsWith("Captured payment " + payment + " "),
                journal -> assertThat(journal).startsWith("Posted journal JNL-").contains("sourceId=" + payment));
    }

    /** The body itself is valid, so only its type is refused. */
    @ParameterizedTest
    @ValueSource(strings = {"text/plain", "application/x-www-form-urlencoded", "application/xml"})
    void aBodyThatIsNotSentAsJsonIsRefusedByItsType(String type) throws Exception {
        String payment = mapper.writeValueAsString(Map.of("amountCents", 5000, "currency", "MYR", "customerId", customer.getId()));
        browser.setContentType(MediaType.parseMediaType(type));

        refused(post("/v1/payments", "typed", payment), 415, "UNSUPPORTED_BODY_TYPE", "Send the request body as application/json");
        assertThat(payments()).isZero();

        browser.setContentType(MediaType.APPLICATION_JSON);
        assertThat(post("/v1/payments", "typed", payment).getStatusCode().value()).isEqualTo(201);
    }

    @Test
    void aPaymentKeyWhoseAnswerExpiredIsTakenAndNotCalledConcurrent() throws Exception {
        assertThat(pay("old-key").getStatusCode().value()).isEqualTo(201);
        assertThat(jdbc.update("UPDATE idempotency_records SET expires_at = now() - interval '1 hour' WHERE merchant_id = ?",
                merchant.getId())).isEqualTo(1);

        refused(pay("old-key"), 409, "CONCURRENT_REQUEST", KEY_TAKEN);
        assertThat(payments()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/payments/", "/v1/ledger/journals/", "/v1/payouts/", "/v1/webhooks/deliveries/",
            "/v1/reconciliation/runs/", "/v1/onboarding/applications/"})
    void aTrailingSlashIsNoRoute(String path) throws Exception {
        refused(get(path), 404, "ROUTE_NOT_FOUND", "There is nothing at this address");
    }

    @ParameterizedTest
    @CsvSource({"/v1/payments, nothing", "/v1/payments, idempotencyKey", "/v1/payments, merchant.apiKeyHash",
            "/v1/ledger/journals, nothing", "/v1/ledger/journals, merchant.apiKeyHash"})
    void listsAreSortedByNoOtherFieldThanTheAllowedOnes(String path, String field) throws Exception {
        refused(get(path + "?sortBy=" + field), 400, "INVALID_PARAMETER", path.equals("/v1/payments")
                ? "sortBy must be one of: createdAt, updatedAt, amountCents, status" : "sortBy must be one of: postedAt");
    }

    @Test
    void paymentsAreSortedByEachAllowedFieldAndJournalsByTheirTime() throws Exception {
        for (long amount : new long[] {2000, 1000, 3000}) captureUndated(merchant, amount);

        for (String field : List.of("createdAt", "updatedAt", "amountCents", "status")) {
            assertThat(values("/v1/payments", field, "asc")).as(field).hasSize(3).isSorted();
            assertThat(values("/v1/payments", field, "desc")).as(field).hasSize(3).isSortedAccordingTo(Comparator.reverseOrder());
        }
        for (HttpHeaders reader : List.of(browser, security().adminHeaders())) {
            browser = reader;
            var oldestFirst = values("/v1/ledger/journals", "postedAt", "asc");
            assertThat(oldestFirst).hasSize(3).doesNotHaveDuplicates().isSorted();
            assertThat(values("/v1/ledger/journals", "postedAt", "desc")).containsExactlyElementsOf(oldestFirst.reversed());
        }
    }

    @Test
    void aPaymentKeyThatIsTooLongToStoreIsRefused() throws Exception {
        refused(pay("k".repeat(101)), 400, "INVALID_PARAMETER", "Idempotency-Key must not be longer than 100 characters");
        assertThat(payments()).isZero();
        assertThat(pay("k".repeat(100)).getStatusCode().value()).isEqualTo(201);
    }

    /** The consumer refuses such a payment's event every time, so the payment would stay CREATED for good. */
    @Test
    void aBlankPaymentKeyIsRefused() throws Exception {
        refused(pay(""), 400, "INVALID_PARAMETER", "Idempotency-Key must not be blank");
        assertThat(payments()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_events_outbox", Long.class)).isZero();
    }

    /** The column for refund keys is longer than the one for payment keys, and such keys may be in use. */
    @Test
    void aRefundKeyThatIsTooLongToStoreIsRefused() throws Exception {
        String refunds = "/v1/payments/" + captureUndated(merchant, 5000) + "/refunds";
        refused(post(refunds, "k".repeat(256), Map.of("amountCents", 1000)), 400, "INVALID_PARAMETER",
                "Idempotency-Key must not be longer than 255 characters");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refunds", Long.class)).isZero();
        assertThat(post(refunds, "k".repeat(255), Map.of("amountCents", 1000)).getStatusCode().value()).isEqualTo(201);
    }

    @Test
    void aRefundReasonThatIsTooLongToStoreIsRefused() throws Exception {
        String refunds = "/v1/payments/" + captureUndated(merchant, 5000) + "/refunds";
        var answer = post(refunds, "long", Map.of("amountCents", 1000, "reason", "r".repeat(256)));

        refused(answer, 400, "VALIDATION_FAILED", "Validation failed for input arguments");
        JsonNode field = mapper.readTree(answer.getBody()).path("validationErrors").path(0);
        assertThat(List.of(field.path("field").asText(), field.path("code").asText())).containsExactly("reason", "TOO_LONG");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refunds", Long.class)).isZero();
        assertThat(post(refunds, "long", Map.of("amountCents", 1000, "reason", "r".repeat(255))).getStatusCode().value()).isEqualTo(201);
    }

    /** PostgreSQL stores no NUL character, neither in text nor in JSON. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefundReasonWithANulCharacterIsRefused(boolean endpoint) throws Exception {
        if (endpoint) addEndpoint();
        UUID payment = captureUndated(merchant, 5000);

        refused(post("/v1/payments/" + payment + "/refunds", "nul", Map.of("amountCents", 1000, "reason", "a\u0000b")),
                400, "VALIDATION_FAILED", "The request contains a character that cannot be stored, such as NUL");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refunds", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, payment)).isEqualTo("CAPTURED");
    }

    @Test
    void metadataWithANulCharacterIsRefused() throws Exception {
        for (var metadata : List.of(Map.of("note", "a\u0000b"), Map.of("a\u0000b", "note"), Map.of("list", List.of("a\u0000b")))) {
            refused(pay("nul", metadata), 400, "VALIDATION_FAILED", "The request contains a character that cannot be stored, such as NUL");
        }
        assertThat(payments()).isZero();
        assertThat(pay("nul", Map.of("note", "ab")).getStatusCode().value()).isEqualTo(201);
    }

    @Test
    void metadataThatIsTooLargeOrTooDeepIsRefused() throws Exception {
        // {"n":""} are 8 bytes. A Chinese character is one character and three bytes.
        for (var metadata : List.of(Map.of("n", "x".repeat(4089)), Map.of("n", "\u4ed8".repeat(1363)), nested(11, false), nested(11, true))) {
            refused(pay("limit", metadata), 400, "VALIDATION_FAILED", METADATA_LIMIT);
        }
        assertThat(payments()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_events_outbox", Long.class)).isZero();

        // An emoji is two characters and four bytes.
        for (var metadata : List.of(Map.of("n", "x".repeat(4088)), Map.of("n", "\ud83d\ude00".repeat(1022)), nested(10, false), nested(10, true))) {
            var created = pay(UUID.randomUUID().toString(), metadata);
            assertThat(created.getStatusCode().value()).as(created.getBody()).isEqualTo(201);
            assertThat(mapper.readTree(created.getBody()).at("/data/metadata")).isEqualTo(mapper.valueToTree(metadata));
        }
    }

    /** From the time without a limit. A refusal could be read as "nothing was paid". */
    @Test
    void aStoredPaymentWithMoreMetadataIsStillShownAndRepeated() throws Exception {
        var large = Map.of("n", "x".repeat(5000));
        String id = mapper.readTree(pay("old", Map.of()).getBody()).at("/data/id").asText();
        String hash = idempotency.computeRequestHash(CreatePaymentRequest.builder().amountCents(5000L).currency("MYR")
                .customerId(customer.getId()).metadata(new TreeMap<>(large)).build());
        jdbc.update("UPDATE idempotency_records SET request_hash = ? WHERE merchant_id = ? AND idempotency_key = 'old'", hash, merchant.getId());
        jdbc.update("UPDATE payments SET metadata = ?::jsonb WHERE id = ?::uuid", mapper.writeValueAsString(large), id);

        assertThat(mapper.readTree(pay("old", large).getBody()).at("/data/id").asText()).isEqualTo(id);
        assertThat(mapper.readTree(get("/v1/payments/" + id).getBody()).at("/data/metadata/n").asText()).hasSize(5000);
        assertThat(mapper.readTree(get("/v1/payments").getBody()).at("/data/content/0/metadata/n").asText()).hasSize(5000);

        jdbc.update("UPDATE idempotency_records SET expires_at = now() - interval '1 hour' WHERE merchant_id = ?", merchant.getId());
        refused(pay("old", large), 409, "CONCURRENT_REQUEST", KEY_TAKEN);
        assertThat(payments()).isEqualTo(1);
    }

    /** The metadata itself is the first level. */
    private static Map<String, ?> nested(int levels, boolean lists) {
        Object value = 1;
        for (int i = 1; i < levels; i++) value = lists ? List.of(value) : Map.of("a", value);
        return Map.of("a", value);
    }

    @Test
    void metadataThatOnlyLooksTheSameIsAnotherRequest() throws Exception {
        var pairs = Map.<Map<String, Object>, Map<String, Object>>of(
                Map.of("a", "1, b=2"), new TreeMap<>(Map.of("a", "1", "b", "2")),
                Map.of("a", 1), Map.of("a", "1"),
                Map.of("list", List.of("x, y")), Map.of("list", List.of("x", "y")));
        for (var pair : pairs.entrySet()) {
            String key = UUID.randomUUID().toString();
            String first = mapper.readTree(pay(key, pair.getKey()).getBody()).path("data").path("id").asText();

            refused(pay(key, pair.getValue()), 409, "IDEMPOTENCY_CONFLICT", "Idempotency key was already used with a different request payload");
            assertThat(mapper.readTree(pay(key, pair.getKey()).getBody()).path("data").path("id").asText()).isNotEmpty().isEqualTo(first);
        }
        assertThat(payments()).isEqualTo(pairs.size());
    }

    /** Otherwise the payment is stored first, and then no answer can be written. */
    @ParameterizedTest
    @ValueSource(strings = {"text/xml", "text/html", "not a type"})
    void everyAnswerIsJsonWhateverTypeIsAskedFor(String accept) throws Exception {
        browser.set(HttpHeaders.ACCEPT, accept);

        var created = pay("accept");
        assertThat(created.getStatusCode().value()).as(created.getBody()).isEqualTo(201);
        assertThat(created.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        String id = mapper.readTree(created.getBody()).path("data").path("id").asText();
        assertThat(mapper.readTree(get("/v1/payments/" + id).getBody()).path("data").path("id").asText()).isEqualTo(id);
        var missing = get("/v1/payments/" + UUID.randomUUID());
        assertThat(missing.getStatusCode().value()).isEqualTo(404);
        assertThat(mapper.readTree(missing.getBody()).path("code").asText()).isEqualTo("PAYMENT_NOT_FOUND");
    }

    @Test
    void aCaptureKeyIsNotStoredSoItsLengthDoesNotMatter() {
        String capture = "/v1/payments/" + authorized(merchant, 5000) + "/capture";
        assertThat(post(capture, "k".repeat(300), null).getStatusCode().value()).isEqualTo(200);
    }

    /** Sends the request while another transaction holds its uncommitted change, and returns the answer after the commit. */
    private ResponseEntity<String> whileUncommitted(Runnable change, Callable<ResponseEntity<String>> request) throws Exception {
        try (var pool = Executors.newSingleThreadExecutor()) {
            Future<ResponseEntity<String>> answer;
            var holder = transactions.getTransaction(null);
            try {
                change.run();
                entities.flush();
                var connection = DataSourceUtils.getConnection(dataSource);
                answer = pool.submit(request);
                // Watched from outside, because a transaction sees only one snapshot of the server's activity.
                var outside = transactions.getTransaction(new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NOT_SUPPORTED));
                try { awaitLockWaiters(1, connection, List.of(answer)); }
                finally { transactions.commit(outside); }
                transactions.commit(holder);
            } finally {
                if (!holder.isCompleted()) transactions.rollback(holder);
            }
            return answer.get(15, TimeUnit.SECONDS);
        }
    }

    private List<String> values(String path, String field, String direction) throws Exception {
        var answer = get(path + "?sortBy=" + field + "&direction=" + direction);
        assertThat(answer.getStatusCode().value()).as(answer.getBody()).isEqualTo(200);
        List<String> values = new ArrayList<>();
        for (JsonNode row : mapper.readTree(answer.getBody()).path("data").path("content")) values.add(row.path(field).asText());
        return values;
    }

    private void refused(ResponseEntity<String> answer, int status, String code, String message) throws Exception {
        JsonNode error = mapper.readTree(answer.getBody());
        assertThat(List.of(answer.getStatusCode().value(), error.path("status").asInt(), error.path("code").asText(), error.path("message").asText()))
                .containsExactly(status, status, code, message);
    }

    private ResponseEntity<String> pay(String key) {
        return post("/v1/payments", key, Map.of("amountCents", 5000, "currency", "MYR", "customerId", customer.getId()));
    }

    private ResponseEntity<String> pay(String key, Map<String, ?> metadata) {
        return post("/v1/payments", key, Map.of("amountCents", 5000, "currency", "MYR", "customerId", customer.getId(), "metadata", metadata));
    }

    private ResponseEntity<String> get(String path) {
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(browser), String.class);
    }

    private ResponseEntity<String> post(String path, String key, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.addAll(browser);
        headers.set("Idempotency-Key", key);
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private List<String> successesLogged() {
        return requestLog.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(line -> line.matches("(Created payment|Captured payment|Posted journal) .*")).toList();
    }

    private long payments() {
        return jdbc.queryForObject("SELECT count(*) FROM payments WHERE merchant_id = ?", Long.class, merchant.getId());
    }

    private void addEndpoint() {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO merchant_webhook_endpoints(id,merchant_id,url,hostname,path,pins,key_id,secret_ref,state,created_by,reason_code)
                VALUES (?,?,'https://receiver.example.test/hook','receiver.example.test','/hook',ARRAY['8.8.8.8'],?,?,'ACTIVE','synthetic-operator','TEST')
                """, id, merchant.getId(), UUID.randomUUID(), "fixture_" + id.toString().replace("-", ""));
    }
}
