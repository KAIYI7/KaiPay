package com.lky.kaipay.integration;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.lky.kaipay.merchant.domain.MerchantStatus;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.Attribution;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A merchant's server asks for a link and a payer without an account uses it, over real HTTP. */
class CheckoutIntegrationTest extends AbstractMerchantIntegrationTest {
    private static final String PAGE = "http://localhost:28081";
    private static final Attribution BY = new Attribution("operator", "TEST");
    @Autowired private CheckoutService service;
    @Autowired private IntegrationPaymentService payments;
    private final UUID reference = UUID.randomUUID();
    private String credential;
    private UUID integration;

    @DynamicPropertySource static void switches(DynamicPropertyRegistry registry) {
        registry.add("kaipay.integrations.merchant-managed", () -> true);
        registry.add("kaipay.checkout.page-origin", () -> PAGE);
    }

    @BeforeEach void createCredential() {
        JsonNode key = createKey(shopUser);
        credential = key.path("credential").asText();
        integration = UUID.fromString(key.path("integrationId").asText());
    }

    @Test void nothingExistsUntilThePayerPressesPay() {
        var answer = open(reference, 4_800);
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
        assertThat(answer.headers().firstValue("Cache-Control")).contains("no-store");
        JsonNode opened = json(answer.body()).path("data");
        assertThat(opened.fieldNames()).toIterable().containsExactlyInAnyOrder("clientReference", "amountCents", "currency",
                "checkoutUrl", "expiresAt", "payment", "simulation");
        assertThat(opened.path("checkoutUrl").asText()).matches(PAGE + "/pay#[A-Za-z0-9_-]{43}");
        assertThat(opened.path("payment").isNull()).isTrue();
        Instant expires = Instant.parse(opened.path("expiresAt").asText());
        assertThat(expires).isBetween(Instant.now().plus(Duration.ofMinutes(29)), Instant.now().plus(Duration.ofMinutes(31)));
        String token = token(opened);

        var seen = payer("GET", "", token);
        assertThat(seen.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(seen.headers().firstValue("Set-Cookie")).isEmpty();
        JsonNode ready = json(seen.body()).path("data");
        assertThat(ready.fieldNames()).toIterable().containsExactlyInAnyOrder("state", "merchantName", "amountCents", "currency",
                "reference", "expiresAt", "secondsLeft", "changedAt", "returnUrl", "simulation");
        assertThat(ready.path("state").asText()).isEqualTo("READY");
        assertThat(ready.path("merchantName").asText()).isEqualTo("Integration key test shop");
        assertThat(ready.path("amountCents").asLong()).isEqualTo(4_800);
        assertThat(ready.path("reference").asText()).isEqualTo(reference.toString().substring(0, 8));
        assertThat(ready.path("secondsLeft").asLong()).isBetween(1_700L, 1_800L);
        assertThat(ready.path("changedAt").isNull()).isTrue();
        assertThat(ready.path("returnUrl").isNull()).isTrue();
        assertThat(get(credential, reference).statusCode()).isEqualTo(404);
        assertThat(paymentRows()).isZero();
        assertThat(count("payment_events_outbox WHERE payload::text LIKE '%" + shop.merchantId() + "%'")).isZero();

        JsonNode paid = state(payer("POST", "/pay", token), "PROCESSING");
        assertThat(paid.path("changedAt").isNull()).isFalse();
        JsonNode payment = json(get(credential, reference).body()).path("data");
        assertThat(payment.path("amountCents").asLong()).isEqualTo(4_800);
        assertThat(seen.body() + paid).doesNotContain(reference.toString(), payment.path("paymentId").asText(), integration.toString(),
                shop.merchantId().toString(), shop.customerId().toString());
        assertThat(jdbc.queryForMap("SELECT merchant_id, customer_id, idempotency_key FROM payments WHERE id = ?::uuid", payment.path("paymentId").asText()))
                .containsEntry("merchant_id", shop.merchantId()).containsEntry("customer_id", shop.customerId())
                .containsEntry("idempotency_key", "int1:" + integration + ":" + reference);

        // Asking again now gives the payment and no link, and the payer's link keeps showing the result.
        JsonNode again = json(open(reference, 4_800).body()).path("data");
        assertThat(again.path("checkoutUrl").isNull()).isTrue();
        assertThat(again.path("expiresAt").isNull()).isTrue();
        assertThat(again.path("payment")).isEqualTo(payment);
        for (var step : List.of(List.of("AUTHORIZED", "APPROVED"), List.of("DECLINED", "DECLINED"), List.of("FAILED", "FAILED"),
                List.of("PROCESSING", "PROCESSING"), List.of("CAPTURED", "APPROVED"))) {
            jdbc.update("UPDATE payments SET status = ? WHERE merchant_id = ?", step.get(0), shop.merchantId());
            state(payer("GET", "", token), step.get(1));
            state(payer("POST", "/pay", token), step.get(1));
        }
        assertThat(paymentRows()).isEqualTo(1);
    }

    @Test void manyPressesAndTheMerchantsServerAtOnceMakeOnePayment() throws Exception {
        String token = link(reference, 1_000);
        CheckoutToken read = CheckoutToken.read(token).orElseThrow();
        IntegrationBinding binding = binding();
        var calls = new ArrayList<Callable<Object>>();
        for (int i = 0; i < 20; i++) {
            calls.add(i % 5 == 0 ? () -> payments.put(binding, reference, 1_000) : () -> service.pay(read).state());
        }
        for (Object outcome : together(calls)) {
            if (outcome instanceof IntegrationPaymentService.Projection projection) assertThat(projection.amountCents()).isEqualTo(1_000);
            else assertThat(outcome).isEqualTo(CheckoutService.State.PROCESSING);
        }
        assertThat(paymentRows()).isEqualTo(1);
        assertThat(count("payment_events_outbox WHERE aggregate_id IN (SELECT id::text FROM payments WHERE merchant_id = '" + shop.merchantId() + "')")).isEqualTo(1);

        UUID second = UUID.randomUUID();
        String other = link(second, 1_000);
        var overHttp = new ArrayList<Callable<Object>>();
        for (int i = 0; i < 12; i++) overHttp.add(() -> payer("POST", "/pay", other).statusCode());
        assertThat(together(overHttp)).contains(200).isSubsetOf(200, 429);
        assertThat(paymentRows()).isEqualTo(2);
    }

    @Test void aPaymentWithAnotherAmountIsNeverShownAsTheResult() throws Exception {
        String token = link(reference, 1_000);
        assertThat(put(credential, reference, 2_000).statusCode()).as("the merchant's server decides").isEqualTo(200);
        JsonNode changed = state(payer("GET", "", token), "AMOUNT_CHANGED");
        assertThat(changed.path("amountCents").asLong()).isEqualTo(1_000);
        assertThat(changed.path("changedAt").isNull()).isTrue();
        refused(payer("POST", "/pay", token), 409, "CHECKOUT_AMOUNT_CHANGED");

        UUID paidFirst = UUID.randomUUID();
        put(credential, paidFirst, 2_000);
        refused(open(paidFirst, 1_000), 409, "IDEMPOTENCY_CONFLICT");
        assertThat(count("integration_checkouts WHERE client_reference = '" + paidFirst + "'")).isZero();
        assertThat(json(open(paidFirst, 2_000).body()).path("data").path("payment").path("amountCents").asLong()).isEqualTo(2_000);

        for (int round = 0; round < 5; round++) {
            UUID raced = UUID.randomUUID();
            CheckoutToken read = CheckoutToken.read(link(raced, 1_000)).orElseThrow();
            IntegrationBinding binding = binding();
            var outcomes = together(List.of(() -> service.pay(read).state(), () -> payments.put(binding, raced, 2_000).amountCents()));
            long amount = jdbc.queryForObject("SELECT amount_cents FROM payments WHERE idempotency_key = ?", Long.class,
                    "int1:" + integration + ":" + raced);
            assertThat(outcomes).isEqualTo(amount == 1_000 ? List.of(CheckoutService.State.PROCESSING, "IDEMPOTENCY_CONFLICT")
                    : List.of("CHECKOUT_AMOUNT_CHANGED", 2_000L));
            assertThat(service.view(read).state()).isEqualTo(amount == 1_000 ? CheckoutService.State.PROCESSING : CheckoutService.State.AMOUNT_CHANGED);
        }
    }

    @Test void aNewLinkReplacesTheOldOneAndTheAmountStays() throws Exception {
        String first = link(reference, 1_000);
        String second = link(reference, 1_000);
        assertThat(second).isNotEqualTo(first);
        refused(payer("GET", "", first), 404, "CHECKOUT_NOT_FOUND");
        refused(payer("POST", "/pay", first), 404, "CHECKOUT_NOT_FOUND");
        refused(open(reference, 1_001), 409, "IDEMPOTENCY_CONFLICT");
        state(payer("GET", "", second), "READY");

        IntegrationBinding binding = binding();
        var links = together(java.util.Collections.nCopies(8, () -> service.open(binding, reference, 1_000).checkoutUrl()));
        assertThat(links.stream().filter(link -> json(payer("GET", "", link.toString().split("#")[1]).body()).path("success").asBoolean())).hasSize(1);
        assertThat(count("integration_checkouts WHERE integration_id = '" + integration + "'")).isEqualTo(1);

        // An expired link is replaced in the same way, and each merchant has its own references.
        jdbc.update("UPDATE integration_checkouts SET expires_at = created_at + interval '1 millisecond'");
        state(payer("GET", "", link(reference, 1_000)), "READY");
        String foreign = createKey(otherUser).path("credential").asText();
        var elsewhere = machine("PUT", "/v1/integrations/checkouts/" + reference, foreign, "{\"amountCents\":5,\"currency\":\"MYR\"}");
        JsonNode theirs = json(payer("GET", "", token(json(elsewhere.body()).path("data"))).body()).path("data");
        assertThat(theirs.path("merchantName").asText()).isEqualTo("Integration key test other");
        assertThat(theirs.path("amountCents").asLong()).isEqualTo(5);
    }

    @Test void afterItsTimeALinkOnlyShowsAResultAndLaterNothing() {
        String token = link(reference, 1_000);
        String paid = link(UUID.randomUUID(), 2_000);
        payer("POST", "/pay", paid);
        jdbc.update("UPDATE integration_checkouts SET expires_at = created_at + interval '1 millisecond'");
        JsonNode expired = state(payer("GET", "", token), "EXPIRED");
        assertThat(expired.path("secondsLeft").asLong()).isZero();
        assertThat(expired.path("amountCents").asLong()).isEqualTo(1_000);
        refused(payer("POST", "/pay", token), 409, "CHECKOUT_EXPIRED");
        state(payer("GET", "", paid), "PROCESSING");
        state(payer("POST", "/pay", paid), "PROCESSING");
        assertThat(paymentRows()).isEqualTo(1);

        state(payer("GET", "", old("23 hours 59 minutes")), "EXPIRED");
        refused(payer("GET", "", old("24 hours 1 minute")), 404, "CHECKOUT_NOT_FOUND");
        refused(payer("POST", "/pay", old("24 hours 1 minute")), 404, "CHECKOUT_NOT_FOUND");
    }

    @Test void aSuspendedMerchantOrRevokedKeysStopOpenLinksButNotResults() {
        String token = link(reference, 1_000);
        String paid = link(UUID.randomUUID(), 2_000);
        state(payer("POST", "/pay", paid), "PROCESSING");
        lifecycle.changeStatus(shop.merchantId(), MerchantStatus.ACTIVE, MerchantStatus.SUSPENDED, BY);
        state(payer("GET", "", token), "CLOSED");
        refused(payer("POST", "/pay", token), 409, "CHECKOUT_CLOSED");
        refused(open(reference, 1_000), 403, "FORBIDDEN");
        state(payer("GET", "", paid), "PROCESSING");
        state(payer("POST", "/pay", paid), "PROCESSING");
        lifecycle.changeStatus(shop.merchantId(), MerchantStatus.SUSPENDED, MerchantStatus.ACTIVE, BY);
        state(payer("GET", "", token), "READY");

        String second = createKey(shopUser).path("key").path("keyId").asText();
        revoke(shopUser, credential.substring(7, credential.indexOf('.')));
        state(payer("GET", "", token), "READY");
        revoke(shopUser, second);
        state(payer("GET", "", token), "CLOSED");
        refused(payer("POST", "/pay", token), 409, "CHECKOUT_CLOSED");
        state(payer("GET", "", paid), "PROCESSING");
        assertThat(paymentRows()).isEqualTo(1);
    }

    @Test void theLinkIsTheOnlyThingThatOpensThePayersRoutesAndItOpensNothingElse() {
        String token = link(reference, 1_000);
        String cookie = String.valueOf(shopUser.getFirst("Cookie"));
        assertThat(cookie).contains("JSESSIONID");
        for (String[] useless : new String[][] {{}, {"Authorization", "Bearer " + credential}, {"Authorization", "Bearer " + token + "="},
                {"Authorization", "Basic " + token}, {"Authorization", token}, {"Authorization", "Bearer " + "A".repeat(43)},
                {"Cookie", cookie}, {"Authorization", "Bearer " + token, "Authorization", "Bearer " + token}}) {
            refused(send("GET", "/v1/checkout", useless), 404, "CHECKOUT_NOT_FOUND");
            refused(send("POST", "/v1/checkout/pay", useless), 404, "CHECKOUT_NOT_FOUND");
        }
        String bearer = "Bearer " + token;
        for (String[] route : new String[][] {{"POST", "/v1/checkout"}, {"PUT", "/v1/checkout/pay"}, {"GET", "/v1/checkout/pay"},
                {"GET", "/v1/checkout/other"}, {"DELETE", "/v1/checkout"}}) {
            refused(send(route[0], route[1], "Authorization", bearer), 404, "CHECKOUT_NOT_FOUND");
        }
        assertThat(paymentRows()).isZero();

        // With the session of someone else's shop beside it, the answer is the same, and the session is left alone.
        var beside = send("GET", "/v1/checkout", "Authorization", bearer, "Cookie", String.valueOf(otherUser.getFirst("Cookie")));
        assertThat(state(beside, "READY").path("merchantName").asText()).isEqualTo("Integration key test shop");
        assertThat(beside.headers().firstValue("Set-Cookie")).isEmpty();
        assertThat(browser(HttpMethod.GET, SETTINGS, null, otherUser).getStatusCode().value()).isEqualTo(200);

        for (String path : List.of("/v1/payments", "/v1/auth/me", "/v1/merchant-integration", "/v1/admin/callbacks",
                "/v1/integrations/payments/" + reference)) {
            assertThat(send("GET", path, "Authorization", bearer, "X-Merchant-Id", shop.merchantId().toString()).statusCode()).as(path).isEqualTo(401);
        }
        assertThat(machine("PUT", "/v1/integrations/checkouts/" + reference, token, "{\"amountCents\":1,\"currency\":\"MYR\"}").statusCode()).isEqualTo(401);
        assertThat(browser(HttpMethod.PUT, "/v1/integrations/checkouts/" + reference, null, shopUser).getStatusCode().value()).isEqualTo(401);
    }

    @Test void onlyThePagesOwnOriginMayPressPay() {
        String bearer = "Bearer " + link(reference, 1_000);
        assertThat(send("POST", "/v1/checkout/pay", "Authorization", bearer, "Origin", "http://shop.example").statusCode()).isEqualTo(403);
        assertThat(send("POST", "/v1/checkout/pay", "Authorization", bearer, "Origin", "null").statusCode()).isEqualTo(403);
        assertThat(paymentRows()).isZero();
        state(send("POST", "/v1/checkout/pay", "Authorization", bearer, "Origin", PAGE), "PROCESSING");
    }

    @Test void onlyTheExactRequestsAreAccepted() {
        String token = link(reference, 1_000);
        String path = "/v1/integrations/checkouts/";
        for (String body : List.of("{}", "{\"amountCents\":0,\"currency\":\"MYR\"}", "{\"amountCents\":1000000001,\"currency\":\"MYR\"}",
                "{\"amountCents\":1,\"currency\":\"USD\"}", "{\"amountCents\":1,\"currency\":\"MYR\",\"returnUrl\":\"http://127.0.0.1:1/\"}")) {
            refused(machine("PUT", path + UUID.randomUUID(), credential, body), 400, "INVALID_REQUEST");
        }
        refused(machine("PUT", path + "not-a-uuid", credential, "{\"amountCents\":1,\"currency\":\"MYR\"}"), 400, "INVALID_REQUEST");
        assertThat(machine("GET", path + reference, credential, null).statusCode()).as("asking again is a PUT").isEqualTo(403);
        assertThat(machine("PUT", path + reference + "/pay", credential, null).statusCode()).isEqualTo(403);
        refused(payer("GET", "?token=x", token), 400, "INVALID_REQUEST");
        refused(machine("POST", "/v1/checkout/pay", token, "{\"amountCents\":1}"), 400, "INVALID_REQUEST");
        assertThat(count("integration_checkouts")).isEqualTo(1);
        assertThat(paymentRows()).isZero();

        // An operator's integration has a merchant without people, and no row that a checkout could belong to.
        var operator = new IntegrationProperties.Binding(UUID.randomUUID(), shop.merchantId(), shop.customerId(), true, List.of());
        assertThatThrownBy(() -> service.open(operator, reference, 1_000)).hasMessage("CHECKOUT_UNAVAILABLE");
    }

    @Test void theLinkIsNeitherStoredNorLogged() {
        Queue<String> logs = new ConcurrentLinkedQueue<>();
        var capture = new AppenderBase<ILoggingEvent>() {
            @Override protected void append(ILoggingEvent event) { logs.add(event.getFormattedMessage() + event.getMDCPropertyMap()); }
        };
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        capture.start();
        root.addAppender(capture);
        String token;
        try {
            token = link(reference, 1_000);
            payer("GET", "", token);
            payer("POST", "/pay", token);
            payer("GET", "?x=1", token);
        } finally {
            root.detachAppender(capture);
            capture.stop();
        }
        String hex = HexFormat.of().formatHex(java.util.Base64.getUrlDecoder().decode(token));
        String row = jdbc.queryForObject("SELECT to_jsonb(c)::text FROM integration_checkouts c", String.class);
        assertThat(row).doesNotContain(token, hex)
                .contains(HexFormat.of().formatHex(CheckoutToken.read(token).orElseThrow().digest()));
        assertThat(String.join("\n", logs)).doesNotContain(token, hex);
        assertThat(CheckoutToken.read(token).orElseThrow().toString() + service.open(binding(), UUID.randomUUID(), 1)).doesNotContain(token, PAGE);
    }

    private IntegrationBinding binding() {
        return new IntegrationKeyStore.MerchantBinding(integration, shop.merchantId(), shop.customerId());
    }

    private HttpResponse<String> open(UUID reference, long amount) {
        return machine("PUT", "/v1/integrations/checkouts/" + reference, credential, "{\"amountCents\":" + amount + ",\"currency\":\"MYR\"}");
    }

    private String link(UUID reference, long amount) {
        var opened = open(reference, amount);
        assertThat(opened.statusCode()).as(opened.body()).isEqualTo(200);
        return token(json(opened.body()).path("data"));
    }

    private static String token(JsonNode opened) { return opened.path("checkoutUrl").asText().split("#")[1]; }

    /** A link that stopped being payable this long ago. */
    private String old(String age) {
        var token = CheckoutToken.create();
        jdbc.update("INSERT INTO integration_checkouts VALUES (?, ?, 100, ?, now() - interval '3 days', now() - ?::interval)",
                integration, UUID.randomUUID(), token.digest(), age);
        return token.text();
    }

    private HttpResponse<String> payer(String method, String path, String token) {
        return send(method, "/v1/checkout" + path, "Authorization", "Bearer " + token);
    }

    private HttpResponse<String> send(String method, String path, String... headers) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15))
                .method(method, HttpRequest.BodyPublishers.noBody());
        for (int i = 0; i < headers.length; i += 2) request.header(headers[i], headers[i + 1]);
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private JsonNode state(HttpResponse<String> answer, String expected) {
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
        JsonNode view = json(answer.body()).path("data");
        assertThat(view.path("state").asText()).isEqualTo(expected);
        return view;
    }

    private void refused(HttpResponse<String> answer, int status, String code) {
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(status);
        assertThat(json(answer.body()).path("code").asText()).isEqualTo(code);
        assertThat(answer.headers().firstValue("Cache-Control")).contains("no-store");
    }

    private long paymentRows() { return count("payments WHERE merchant_id = '" + shop.merchantId() + "'"); }

    /** What each call returned, or the code of its refusal. */
    private static List<Object> together(List<? extends Callable<?>> calls) throws Exception {
        var start = new CyclicBarrier(calls.size());
        try (var threads = Executors.newFixedThreadPool(calls.size())) {
            var running = new ArrayList<Future<Object>>();
            for (var call : calls) {
                running.add(threads.submit(() -> {
                    start.await();
                    try { return call.call(); } catch (IntegrationFailure failure) { return failure.code; }
                }));
            }
            var outcomes = new ArrayList<>();
            for (var one : running) outcomes.add(one.get());
            return outcomes;
        }
    }
}
