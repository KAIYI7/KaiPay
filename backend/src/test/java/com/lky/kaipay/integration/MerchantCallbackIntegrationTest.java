package com.lky.kaipay.integration;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.lky.kaipay.merchant.domain.MerchantStatus;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.Attribution;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.MerchantRef;
import com.lky.kaipay.security.DemoIdentityStore;
import com.lky.kaipay.security.SecurityHttpFixtures;
import com.lky.kaipay.webhook.callback.CallbackReason;
import com.lky.kaipay.webhook.callback.CallbackReviewService;
import com.lky.kaipay.webhook.delivery.LocalWebhookReceiver;
import com.lky.kaipay.webhook.delivery.LocalWebhookReceiver.Received;
import com.lky.kaipay.webhook.delivery.LocalWebhookReceiver.Reply;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** Callbacks from the request to the delivered event, against a real server on this computer. */
class MerchantCallbackIntegrationTest extends AbstractMerchantIntegrationTest {
    private static final LocalWebhookReceiver RECEIVER = LocalWebhookReceiver.SHARED;
    private static final String CALLBACK = SETTINGS + "/callback";
    private static final String ADMIN = "/v1/admin/callbacks";
    private static final Map<String, String> REASON = Map.of("reasonCode", "SECURITY_CONCERN");
    private final String url = RECEIVER.origin() + "/hook";
    @Autowired private HikariDataSource pool;
    @Autowired private CallbackReviewService reviews;
    @Autowired private DemoIdentityStore identities;
    private HttpHeaders admin;

    @DynamicPropertySource static void localDemo(DynamicPropertyRegistry registry) { RECEIVER.configure(registry); }

    @BeforeEach void prepare() {
        RECEIVER.reset();
        admin = security().adminHeaders();
    }

    @Test void anApprovedAndProvenAddressReceivesSignedEvents() {
        JsonNode empty = callback(shopUser);
        assertThat(empty.path("enabled").asBoolean()).isTrue();
        assertThat(empty.path("allowedOrigins")).hasSize(1).first().satisfies(origin -> assertThat(origin.asText()).isEqualTo(RECEIVER.origin()));
        assertThat(empty.path("latest").isNull()).isTrue();

        JsonNode requested = data(post("", Map.of("url", url)));
        assertThat(requested.path("state").asText()).isEqualTo("REQUESTED");
        assertThat(post("/secret").getStatusCode().value()).as("not approved yet").isEqualTo(409);
        assertThat(post("/activate").getStatusCode().value()).isEqualTo(409);
        JsonNode review = data(browser(HttpMethod.GET, ADMIN + "?state=REQUESTED", null, admin)).path("content").get(0);
        assertThat(review.path("id")).isEqualTo(requested.path("id"));
        assertThat(review.path("url").asText()).isEqualTo(url);
        assertThat(review.path("merchantId").asText()).isEqualTo(shop.merchantId().toString());
        assertThat(review.path("requestedBy").path("username").asText()).startsWith("fixture-");
        assertThat(review.path("requesterInvitedBy").isNull()).isTrue();
        assertThat(data(admin(requested, "approve", null)).path("state").asText()).isEqualTo("APPROVED");
        assertThat(post("/activate").getBody()).contains("Create the signing secret first");

        String keyId = secret();
        assertThat(count("merchant_webhook_endpoints WHERE merchant_id = '" + shop.merchantId() + "'")).isZero();
        assertThat(RECEIVER.received()).isEmpty();
        JsonNode outcome = data(post("/activate"));
        assertThat(outcome.path("activated").asBoolean()).as(outcome.toString()).isTrue();
        assertThat(outcome.path("test").path("proven").asBoolean()).isTrue();
        Received test = RECEIVER.received().getFirst();
        assertThat(test.genuine()).isTrue();
        assertThat(new String(test.body(), StandardCharsets.UTF_8)).matches("\\{\"id\":\"" + outcome.path("test").path("eventId").asText()
                + "\",\"type\":\"webhook\\.test\",\"version\":1,\"occurred_at\":\"[0-9T:.-]+Z\",\"merchant_id\":\"" + shop.merchantId()
                + "\",\"data\":\\{\"challenge\":\"[0-9a-f]{32}\"}}");
        assertThat(jdbc.queryForMap("SELECT url, hostname, path, pins::text AS pins, key_id::text AS key_id, state FROM merchant_webhook_endpoints WHERE merchant_id = ?",
                shop.merchantId())).isEqualTo(Map.of("url", url, "hostname", "127.0.0.1", "path", "/hook", "pins", "{127.0.0.1}", "key_id", keyId, "state", "ACTIVE"));

        UUID delivery = deliver(shop);
        awaitState(delivery, "DELIVERED");
        assertThat(RECEIVER.events()).hasSize(1).first().satisfies(event -> {
            assertThat(event.genuine()).isTrue();
            assertThat(event.keyId()).isEqualTo(keyId);
            assertThat(event.headers()).containsEntry("webhook-delivery-id", delivery.toString());
        });
        JsonNode settings = callback(shopUser);
        assertThat(settings.path("active").path("url").asText()).isEqualTo(url);
        assertThat(settings.path("active")).isEqualTo(settings.path("latest"));
        assertThat(settings.path("tests").get(0).path("result").asText()).isEqualTo("ACCEPTED");
        assertThat(callback(otherUser).path("latest").isNull()).as("another merchant sees nothing").isTrue();
        assertThat(post("", Map.of("url", url)).getBody()).contains("already active");
    }

    @Test void onlyTheRightPeopleReachTheRoutes() {
        UUID id = UUID.fromString(data(post("", Map.of("url", url))).path("id").asText());
        HttpHeaders anonymous = anonymous();
        HttpHeaders foreign = new HttpHeaders();
        foreign.putAll(otherUser);
        foreign.set("X-Merchant-Id", shop.merchantId().toString());
        HttpHeaders administrator = new HttpHeaders();
        administrator.putAll(admin);
        administrator.set("X-Merchant-Id", shop.merchantId().toString());
        for (String action : List.of("", "/secret", "/activate", "/test", "/rotate", "/withdraw", "/disable")) {
            Object body = action.isEmpty() ? Map.of("url", url) : null;
            assertThat(browser(HttpMethod.POST, CALLBACK + action, body, anonymous).getStatusCode().value()).as(action).isEqualTo(401);
            for (HttpHeaders user : List.of(foreign, administrator, withoutToken(shopUser))) {
                assertThat(browser(HttpMethod.POST, CALLBACK + action, body, user).getStatusCode().value()).as(action).isEqualTo(403);
            }
        }
        assertThat(browser(HttpMethod.GET, CALLBACK, null, anonymous).getStatusCode().value()).isEqualTo(401);
        assertThat(browser(HttpMethod.GET, CALLBACK, null, foreign).getStatusCode().value()).isEqualTo(403);
        assertThat(browser(HttpMethod.GET, CALLBACK, null, administrator).getStatusCode().value()).isEqualTo(403);
        for (String action : List.of("approve", "reject", "revoke")) {
            String path = ADMIN + "/" + id + "/" + action;
            assertThat(browser(HttpMethod.POST, path, REASON, anonymous).getStatusCode().value()).as(action).isEqualTo(401);
            assertThat(browser(HttpMethod.POST, path, REASON, shopUser).getStatusCode().value()).as(action).isEqualTo(403);
            assertThat(browser(HttpMethod.POST, path, REASON, withoutToken(admin)).getStatusCode().value()).as(action).isEqualTo(403);
            assertThat(browser(HttpMethod.POST, ADMIN + "/" + UUID.randomUUID() + "/" + action, REASON, admin).getStatusCode().value()).isEqualTo(404);
        }
        assertThat(browser(HttpMethod.GET, ADMIN, null, shopUser).getStatusCode().value()).isEqualTo(403);
        for (String action : List.of("reject", "revoke")) {
            assertThat(browser(HttpMethod.POST, ADMIN + "/" + id + "/" + action, Map.of(), admin).getStatusCode().value()).isEqualTo(400);
        }
        assertThat(callback(shopUser).path("latest").path("state").asText()).isEqualTo("REQUESTED");
    }

    /** The route rules already refuse a merchant, so only a direct call shows that the service does too. */
    @Test void theReviewItselfAlsoRefusesAMerchant() {
        JsonNode requested = data(post("", Map.of("url", url)));
        UUID id = UUID.fromString(requested.path("id").asText());
        var merchant = identities.findById(UUID.fromString(requested.path("requestedBy").path("userId").asText())).orElseThrow();
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(merchant, null, merchant.getAuthorities()));
        try {
            assertThatThrownBy(() -> reviews.callbacks(null, 0, 20)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> reviews.approve(id)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> reviews.reject(id, CallbackReason.WRONG_ADDRESS)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> reviews.revoke(id, CallbackReason.WRONG_ADDRESS)).isInstanceOf(AccessDeniedException.class);
        } finally {
            SecurityContextHolder.clearContext();
        }
        assertThat(callback(shopUser).path("latest").path("state").asText()).isEqualTo("REQUESTED");
    }

    @Test void otherAddressesAreRefusedAtTheRequest() {
        for (String refused : List.of("https://shop.example/hook", "http://localhost:80/hook", RECEIVER.origin() + "/hook?x=1", RECEIVER.origin(), "")) {
            var answer = post("", Map.of("url", refused));
            assertThat(answer.getStatusCode().value()).as(refused).isEqualTo(400);
            assertThat(answer.getBody()).contains(RECEIVER.origin());
        }
        assertThat(post("", Map.of()).getStatusCode().value()).isEqualTo(400);
        assertThat(count("merchant_webhook_requests")).isZero();
        assertThat(RECEIVER.received()).isEmpty();
    }

    @Test void aServerWithoutTheProofNeverBecomesActive() {
        approved(url);
        String keyId = secret();
        String oldProof = RECEIVER.proof(keyId, "0".repeat(32));
        byte[] wrongSecret = new byte[32];
        var answers = new java.util.LinkedHashMap<String, java.util.function.Function<Received, Reply>>();
        answers.put("no proof", message -> Reply.of(200));
        answers.put("a proof for another challenge", message -> proof(oldProof));
        answers.put("an echoed signature", message -> proof(message.headers().get("webhook-signature")));
        answers.put("a proof with another secret", message -> {
            RECEIVER.trust("other", Base64.getUrlEncoder().withoutPadding().encodeToString(wrongSecret));
            return proof(RECEIVER.proof("other", message.json().path("data").path("challenge").asText()));
        });
        answers.put("a proof with an error", message -> new Reply(500, RECEIVER.correct(message).headers()));
        answers.forEach((name, answer) -> {
            forgetTests();
            RECEIVER.answer(answer);
            JsonNode outcome = data(post("/activate"));
            assertThat(outcome.path("activated").asBoolean()).as(name).isFalse();
            assertThat(outcome.path("test").path("proven").asBoolean()).as(name).isFalse();
        });
        assertThat(RECEIVER.received()).hasSize(5);
        assertThat(count("merchant_webhook_endpoints WHERE merchant_id = '" + shop.merchantId() + "'")).isZero();
        assertThat(callback(shopUser).path("latest").path("state").asText()).isEqualTo("APPROVED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"withdrawn", "revoked", "new secret", "suspended", "enrolled by an operator"})
    void nothingIsActivatedIfSomethingChangedDuringTheTest(String change) throws Exception {
        JsonNode request = approved(url);
        secret();
        JsonNode outcome = whileTesting("/activate", () -> {
            // The delivery worker uses one now and then; the waiting test must not keep one all the time.
            await().atMost(Duration.ofSeconds(1)).pollInterval(Duration.ofMillis(5)).until(() -> pool.getHikariPoolMXBean().getActiveConnections() == 0);
            switch (change) {
                case "withdrawn" -> data(post("/withdraw"));
                case "revoked" -> data(admin(request, "revoke", REASON));
                case "new secret" -> data(post("/secret"));
                case "suspended" -> lifecycle.changeStatus(shop.merchantId(), MerchantStatus.ACTIVE, MerchantStatus.SUSPENDED, new Attribution("test", "TEST"));
                default -> enroll(shop, "operator-alias");
            }
        });
        assertThat(outcome.path("test").path("proven").asBoolean()).as("the test itself worked").isTrue();
        assertThat(outcome.path("activated").asBoolean()).isFalse();
        assertThat(count("merchant_webhook_endpoints WHERE secret_ref LIKE 'portal-%' AND merchant_id = '" + shop.merchantId() + "'")).isZero();
        assertThat(jdbc.queryForObject("SELECT proven FROM merchant_webhook_tests", Boolean.class)).isTrue();
    }

    @Test void oneTestAtATimeAndOneInTenSeconds() throws Exception {
        approved(url);
        secret();
        var second = new ArrayList<Integer>();
        JsonNode outcome = whileTesting("/activate", () -> second.add(post("/activate").getStatusCode().value()));
        assertThat(second).containsExactly(409);
        assertThat(outcome.path("activated").asBoolean()).isTrue();
        assertThat(post("/test").getBody()).contains("ten seconds");
        assertThat(RECEIVER.received()).hasSize(1);
        forgetTests();
        jdbc.update("INSERT INTO merchant_webhook_tests (id, request_id, key_id, started_by, started_at, result) SELECT gen_random_uuid(), id, key_id, "
                + "requested_by, now() - interval '20 seconds', 'STARTED' FROM merchant_webhook_requests");
        assertThat(post("/test").getStatusCode().value()).as("still running").isEqualTo(409);
        forgetTests();
        jdbc.update("INSERT INTO merchant_webhook_tests (id, request_id, key_id, started_by, started_at, result) SELECT gen_random_uuid(), id, key_id, "
                + "requested_by, now() - interval '31 seconds', 'STARTED' FROM merchant_webhook_requests");
        assertThat(callback(shopUser).path("tests").get(0).path("result").asText()).isEqualTo("UNKNOWN");
        JsonNode again = data(post("/test"));
        assertThat(again.path("test").path("proven").asBoolean()).isTrue();
        assertThat(again.path("activated").asBoolean()).isFalse();
    }

    @Test void aNewSecretReplacesTheOldOneAndCancelsItsUnsentEvents() {
        String first = active();
        assertThat(callback(shopUser).path("rotatableUrl").asText()).isEqualTo(url);
        JsonNode rotation = data(post("/rotate"));
        assertThat(rotation.path("state").asText()).as("no second review for the same address").isEqualTo("APPROVED");
        assertThat(rotation.path("rotation").asBoolean()).isTrue();
        assertThat(post("/rotate").getStatusCode().value()).isEqualTo(409);
        String lost = secret();
        String second = secret();
        assertThat(List.of(first, lost, second)).doesNotHaveDuplicates();

        RECEIVER.answer(message -> message.isTest() ? RECEIVER.correct(message) : Reply.of(503));
        UUID unsent = deliver(shop);
        await().untilAsserted(() -> assertThat(delivery(unsent, "last_result")).isEqualTo("HTTP_RETRYABLE"));
        forgetTests();
        assertThat(data(post("/activate")).path("activated").asBoolean()).isTrue();
        makeDue(unsent);
        awaitState(unsent, "CANCELLED");
        assertThat(jdbc.queryForList("SELECT retirement_reason_code FROM merchant_webhook_endpoints WHERE state = 'RETIRED' AND merchant_id = ?",
                String.class, shop.merchantId())).containsExactly("PORTAL_REPLACED");

        RECEIVER.answer(RECEIVER::correct);
        RECEIVER.received().clear();
        awaitState(deliver(shop), "DELIVERED");
        assertThat(RECEIVER.events()).extracting(Received::keyId).containsExactly(second);
    }

    @Test void theMerchantCanContinueAfterDisablingButNotAfterARevocation() {
        active();
        assertThat(data(post("/disable")).path("state").asText()).isEqualTo("DISABLED");
        assertThat(post("/disable").getStatusCode().value()).isEqualTo(409);
        assertThat(count("merchant_webhook_endpoints WHERE state = 'ACTIVE' AND merchant_id = '" + shop.merchantId() + "'")).isZero();
        data(post("/rotate"));
        secret();
        forgetTests();
        assertThat(data(post("/activate")).path("activated").asBoolean()).isTrue();

        JsonNode running = callback(shopUser).path("active");
        data(post("/rotate"));
        assertThat(data(admin(running, "revoke", REASON)).path("state").asText()).isEqualTo("REVOKED");
        JsonNode after = callback(shopUser);
        assertThat(after.path("active").isNull()).isTrue();
        assertThat(after.path("latest").path("state").asText()).as("the rotation ended with it").isEqualTo("REVOKED");
        assertThat(after.path("latest").path("reasonCode").asText()).isEqualTo("SECURITY_CONCERN");
        assertThat(after.path("rotatableUrl").isNull()).isTrue();
        assertThat(post("/rotate").getStatusCode().value()).isEqualTo(409);
        assertThat(count("merchant_webhook_endpoints WHERE state = 'ACTIVE' AND merchant_id = '" + shop.merchantId() + "'")).isZero();
        assertThat(data(post("", Map.of("url", url))).path("state").asText()).as("back to a review").isEqualTo("REQUESTED");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void disablingDuringATestIsNotUndoneByIt(boolean newSecretForTheSameAddress) throws Exception {
        active();
        if (newSecretForTheSameAddress) data(post("/rotate")); else approved(url + "2");
        secret();
        forgetTests();
        JsonNode outcome = whileTesting("/activate", () -> data(post("/disable")));
        assertThat(outcome.path("test").path("proven").asBoolean()).isTrue();
        assertThat(outcome.path("activated").asBoolean()).isFalse();
        assertThat(callback(shopUser).path("active").isNull()).isTrue();
        assertThat(count("merchant_webhook_endpoints WHERE state = 'ACTIVE' AND merchant_id = '" + shop.merchantId() + "'")).isZero();
        forgetTests();
        RECEIVER.answer(RECEIVER::correct);
        assertThat(data(post("/activate")).path("activated").asBoolean()).as("on purpose, afterwards").isTrue();
    }

    @Test void aDisabledCallbackCanBeRevokedSoItsAddressNeedsAReviewAgain() {
        active();
        JsonNode disabled = data(post("/disable"));
        data(post("", Map.of("url", url + "2")));
        data(post("/withdraw"));
        assertThat(callback(shopUser).path("rotatableUrl").asText()).as("not the withdrawn address").isEqualTo(url);
        assertThat(data(admin(disabled, "revoke", REASON)).path("state").asText()).isEqualTo("REVOKED");
        assertThat(callback(shopUser).path("rotatableUrl").isNull()).isTrue();
        assertThat(post("/rotate").getStatusCode().value()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT retirement_reason_code FROM merchant_webhook_endpoints WHERE merchant_id = ?", String.class, shop.merchantId()))
                .as("who disabled it stays on record").isEqualTo("PORTAL_DISABLED");
    }

    @Test void onlyTheLastCallbackStaysDisabledSoRevokingItLeavesNothingBehind() {
        active();
        JsonNode first = data(post("/disable"));
        data(post("/rotate"));
        secret();
        forgetTests();
        assertThat(data(post("/activate")).path("activated").asBoolean()).isTrue();
        assertThat(admin(first, "revoke", REASON).getBody()).contains("already REPLACED");
        data(admin(callback(shopUser).path("active"), "revoke", REASON));
        assertThat(callback(shopUser).path("rotatableUrl").isNull()).isTrue();
        assertThat(count("merchant_webhook_endpoints WHERE state = 'ACTIVE' AND merchant_id = '" + shop.merchantId() + "'")).isZero();
    }

    @Test void revokingOnlyTheNewSecretAlsoAsksForAReview() {
        active();
        JsonNode rotation = data(post("/rotate"));
        data(admin(rotation, "revoke", REASON));
        assertThat(callback(shopUser).path("active").path("state").asText()).isEqualTo("ACTIVATED");
        assertThat(post("/rotate").getStatusCode().value()).isEqualTo(409);
        approved(url);
        secret();
        forgetTests();
        assertThat(data(post("/activate")).path("activated").asBoolean()).as("the same address after a review").isTrue();
        assertThat(callback(shopUser).path("rotatableUrl").asText()).isEqualTo(url);

        JsonNode second = data(post("/rotate"));
        data(admin(second, "revoke", REASON));
        data(post("/disable"));
        assertThat(post("/rotate").getStatusCode().value()).isEqualTo(409);
    }

    @Test void approvingAndWithdrawingAtTheSameTimeHasOneWinner() throws Exception {
        JsonNode request = data(post("", Map.of("url", url)));
        List<Integer> answers = together(() -> admin(request, "approve", null), () -> post("/withdraw"));
        String state = callback(shopUser).path("latest").path("state").asText();
        assertThat(state).as("withdrawing also ends an approval").isEqualTo("WITHDRAWN");
        assertThat(answers.get(1)).isEqualTo(200);
        assertThat(answers.get(0)).isIn(200, 409);
        assertThat(admin(request, "approve", null).getStatusCode().value()).isEqualTo(409);
        assertThat(admin(request, "reject", REASON).getStatusCode().value()).isEqualTo(409);

        assertThat(together(() -> post("", Map.of("url", url)), () -> post("", Map.of("url", url + "2")))).containsExactlyInAnyOrder(201, 409);
        assertThat(count("merchant_webhook_requests WHERE state = 'REQUESTED'")).isEqualTo(1);
    }

    @Test void anEndpointEnrolledByAnOperatorIsNeitherReplacedNorServed() {
        UUID endpoint = enroll(shop, "operator-alias");
        UUID event = deliver(shop);
        String before = row(event);
        assertThat(callback(shopUser).path("operatorManaged").asBoolean()).isTrue();
        assertThat(post("", Map.of("url", url)).getBody()).contains("An operator manages");

        shopUser = otherUser;
        MerchantRef first = shop;
        shop = other;
        active();
        awaitState(deliver(shop), "DELIVERED");
        assertThat(row(event)).as("neither sent nor failed").isEqualTo(before);
        assertThat(count("merchant_webhook_endpoints WHERE state = 'ACTIVE' AND id = '" + endpoint + "' AND merchant_id = '" + first.merchantId() + "'")).isEqualTo(1);
    }

    @Test void anEventIsSentAgainAfterAnErrorOrACrash() {
        active();
        RECEIVER.answer(message -> Reply.of(RECEIVER.events().size() == 1 ? 503 : 200));
        UUID delivery = deliver(shop);
        await().untilAsserted(() -> assertThat(delivery(delivery, "last_result")).isEqualTo("HTTP_RETRYABLE"));
        makeDue(delivery);
        awaitState(delivery, "DELIVERED");

        // As if KaiPay had stopped after sending and before noting the answer.
        UUID attempt = jdbc.queryForObject("SELECT id FROM merchant_webhook_attempts WHERE delivery_id = ? AND ordinal = 2", UUID.class, delivery);
        jdbc.update("UPDATE merchant_webhook_deliveries SET state = 'IN_FLIGHT', delivered_at = NULL, current_attempt_id = ?, claim_deadline = now() WHERE id = ?",
                attempt, delivery);
        await().untilAsserted(() -> assertThat(delivery(delivery, "state")).isEqualTo("PENDING"));
        makeDue(delivery);
        awaitState(delivery, "DELIVERED");
        assertThat(RECEIVER.events()).hasSize(3).allMatch(Received::genuine);
        assertThat(RECEIVER.events()).extracting(event -> event.json().path("id").asText()).containsOnly(RECEIVER.events().getFirst().json().path("id").asText());
        assertThat(RECEIVER.events()).extracting(event -> new String(event.body(), StandardCharsets.UTF_8)).containsOnly(
                new String(RECEIVER.events().getFirst().body(), StandardCharsets.UTF_8));
    }

    @Test void anotherMasterKeySignsNothing() {
        approved(url);
        secret();
        String foreign = "portal-v1_0000000000000000_";
        jdbc.update("UPDATE merchant_webhook_requests SET secret_ref = ? || key_id", foreign);
        assertThat(post("/activate").getBody()).contains("Create a new secret");
        jdbc.update("INSERT INTO merchant_webhook_endpoints (id, merchant_id, url, hostname, path, pins, key_id, secret_ref, state, created_by, reason_code) "
                + "SELECT gen_random_uuid(), merchant_id, url, '127.0.0.1', '/hook', ARRAY['127.0.0.1'], key_id, secret_ref, 'ACTIVE', 'test', 'TEST' FROM merchant_webhook_requests");
        UUID delivery = deliver(shop);
        awaitState(delivery, "TERMINAL");
        assertThat(delivery(delivery, "last_result")).isEqualTo("CONFIGURATION");
        assertThat(RECEIVER.received()).isEmpty();
    }

    @Test void theSecretAndTheMasterKeyAreShownNowhereElse() throws Exception {
        Queue<String> logged = new ConcurrentLinkedQueue<>();
        var recorder = new AppenderBase<ILoggingEvent>() {
            @Override protected void append(ILoggingEvent event) { logged.add(event.getFormattedMessage() + event.getThrowableProxy()); }
        };
        var root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        recorder.setContext(root.getLoggerContext());
        recorder.start();
        root.addAppender(recorder);
        try {
            approved(url);
            var response = post("/secret");
            assertThat(response.getHeaders().getCacheControl()).contains("no-store");
            JsonNode created = data(response);
            String secret = created.path("secret").asText();
            assertThat(secret).matches("[A-Za-z0-9_-]{43}");
            RECEIVER.trust(created.path("keyId").asText(), secret);
            String answers = post("/activate").getBody() + browser(HttpMethod.GET, CALLBACK, null, shopUser).getBody()
                    + browser(HttpMethod.GET, ADMIN, null, admin).getBody() + browser(HttpMethod.GET, "/v1/webhooks/endpoint", null, shopUser).getBody();
            awaitState(deliver(shop), "DELIVERED");
            String stored = "";
            for (String table : List.of("merchant_webhook_requests", "merchant_webhook_tests", "merchant_webhook_endpoints", "merchant_webhook_deliveries")) {
                stored += jdbc.queryForObject("SELECT jsonb_agg(to_jsonb(t))::text FROM " + table + " t", String.class);
            }
            byte[] master = Files.readAllBytes(RECEIVER.directory().resolve("portal-master.key"));
            assertThat(logged).anyMatch(line -> line.contains("Callback test finished"));
            for (byte[] raw : List.of(Base64.getUrlDecoder().decode(secret), master)) {
                for (String form : List.of(Base64.getUrlEncoder().withoutPadding().encodeToString(raw), Base64.getEncoder().encodeToString(raw),
                        HexFormat.of().formatHex(raw))) {
                    assertThat(answers).doesNotContain(form);
                    assertThat(stored).doesNotContain(form);
                    assertThat(logged).noneMatch(line -> line.contains(form));
                }
            }
        } finally {
            root.detachAppender(recorder);
        }
    }

    @Test void aSuspendedMerchantCannotBeApprovedButCanBeRevoked() {
        JsonNode request = data(post("", Map.of("url", url)));
        var by = new Attribution("test", "TEST");
        lifecycle.changeStatus(shop.merchantId(), MerchantStatus.ACTIVE, MerchantStatus.SUSPENDED, by);
        assertThat(admin(request, "approve", null).getStatusCode().value()).isEqualTo(409);
        assertThat(post("/withdraw").getStatusCode().value()).isEqualTo(403);
        lifecycle.changeStatus(shop.merchantId(), MerchantStatus.SUSPENDED, MerchantStatus.ACTIVE, by);
        data(admin(request, "approve", null));
        lifecycle.changeStatus(shop.merchantId(), MerchantStatus.ACTIVE, MerchantStatus.SUSPENDED, by);
        assertThat(data(admin(request, "revoke", REASON)).path("state").asText()).isEqualTo("REVOKED");
    }

    // --- helpers

    private ResponseEntity<String> post(String action) { return post(action, null); }
    private ResponseEntity<String> post(String action, Object body) { return browser(HttpMethod.POST, CALLBACK + action, body, shopUser); }
    private ResponseEntity<String> admin(JsonNode callback, String action, Object body) {
        return browser(HttpMethod.POST, ADMIN + "/" + callback.path("id").asText() + "/" + action, body, admin);
    }
    private JsonNode callback(HttpHeaders user) { return data(browser(HttpMethod.GET, CALLBACK, null, user)); }

    private JsonNode approved(String address) {
        JsonNode request = data(post("", Map.of("url", address)));
        return data(admin(request, "approve", null));
    }

    /** Creates the secret, gives it to the receiver and returns the key ID. */
    private String secret() {
        JsonNode created = data(post("/secret"));
        RECEIVER.trust(created.path("keyId").asText(), created.path("secret").asText());
        return created.path("keyId").asText();
    }

    private String active() {
        approved(url);
        String keyId = secret();
        assertThat(data(post("/activate")).path("activated").asBoolean()).isTrue();
        return keyId;
    }

    /** Runs the change while the receiver holds its answer back, then returns the outcome of the test. */
    private JsonNode whileTesting(String action, Runnable change) throws Exception {
        var arrived = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        RECEIVER.answer(message -> {
            Reply reply = RECEIVER.correct(message);
            arrived.countDown();
            try { assertThat(release.await(2500, TimeUnit.MILLISECONDS)).isTrue(); } catch (InterruptedException stop) { throw new IllegalStateException(stop); }
            return reply;
        });
        try (var threads = Executors.newSingleThreadExecutor()) {
            Future<ResponseEntity<String>> outcome = threads.submit(() -> post(action));
            assertThat(arrived.await(10, TimeUnit.SECONDS)).isTrue();
            try { change.run(); } finally { release.countDown(); }
            return data(outcome.get(20, TimeUnit.SECONDS));
        }
    }

    /** Both requests wait behind the merchant's lock before either can go on. */
    private List<Integer> together(java.util.function.Supplier<ResponseEntity<String>> one, java.util.function.Supplier<ResponseEntity<String>> two) throws Exception {
        try (var threads = Executors.newFixedThreadPool(2);
             var holder = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            holder.setAutoCommit(false);
            Future<ResponseEntity<String>> first;
            Future<ResponseEntity<String>> second;
            try (var statement = holder.createStatement()) {
                statement.execute("SELECT 1 FROM merchants WHERE id = '" + shop.merchantId() + "' FOR NO KEY UPDATE");
                first = threads.submit(one::get);
                second = threads.submit(two::get);
                await().atMost(Duration.ofSeconds(10)).until(() -> count("pg_stat_activity WHERE datname = current_database() "
                        + "AND cardinality(pg_blocking_pids(pid)) > 0") >= 2);
            } finally { holder.rollback(); }
            return List.of(first.get(20, TimeUnit.SECONDS).getStatusCode().value(), second.get(20, TimeUnit.SECONDS).getStatusCode().value());
        }
    }

    private static Reply proof(String value) { return new Reply(200, Map.of("Webhook-Test-Proof", value)); }

    private void forgetTests() { jdbc.update("DELETE FROM merchant_webhook_tests"); }

    private UUID enroll(MerchantRef merchant, String alias) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO merchant_webhook_endpoints (id, merchant_id, url, hostname, path, pins, key_id, secret_ref, state, created_by, reason_code) "
                + "VALUES (?, ?, 'https://receiver.example.test/hook', 'receiver.example.test', '/hook', ARRAY['8.8.8.8'], ?, ?, 'ACTIVE', 'test', 'TEST')",
                id, merchant.merchantId(), UUID.randomUUID(), alias);
        return id;
    }

    /** An event for the merchant's active endpoint, due now, as the payment transaction would record it. */
    private UUID deliver(MerchantRef merchant) {
        UUID payment = UUID.randomUUID();
        UUID event = UUID.randomUUID();
        UUID delivery = UUID.randomUUID();
        jdbc.update("INSERT INTO payments (id, merchant_id, customer_id, amount_cents, currency, status, idempotency_key) VALUES (?, ?, ?, 863, 'MYR', 'AUTHORIZED', ?)",
                payment, merchant.merchantId(), merchant.customerId(), payment.toString());
        jdbc.update("""
                INSERT INTO merchant_webhook_deliveries (id, event_id, merchant_id, endpoint_id, notification_key, event_type, event_version, payment_id,
                                                         occurred_at, payload, state, next_attempt_at, expires_at)
                SELECT ?, ?, merchant_id, id, ?, 'payment.authorized', 1, ?, now(), ?, 'PENDING', now(), now() + interval '24 hours'
                  FROM merchant_webhook_endpoints WHERE merchant_id = ? AND state = 'ACTIVE'
                """, delivery, event, "authorization:" + payment, payment, ("{\"id\":\"" + event + "\",\"type\":\"payment.authorized\",\"version\":1}")
                .getBytes(StandardCharsets.UTF_8), merchant.merchantId());
        return delivery;
    }

    private String delivery(UUID id, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM merchant_webhook_deliveries WHERE id = ?", String.class, id);
    }

    private String row(UUID delivery) {
        return jdbc.queryForObject("SELECT to_jsonb(d)::text FROM merchant_webhook_deliveries d WHERE id = ?", String.class, delivery);
    }

    private void awaitState(UUID delivery, String state) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(delivery(delivery, "state")).isEqualTo(state));
    }

    private void makeDue(UUID delivery) {
        jdbc.update("UPDATE merchant_webhook_deliveries SET next_attempt_at = now() WHERE id = ? AND state = 'PENDING'", delivery);
    }

    private HttpHeaders anonymous() {
        var browser = new SecurityHttpFixtures.Browser();
        security().refresh(browser);
        HttpHeaders headers = browser.headers();
        headers.set("X-Merchant-Id", shop.merchantId().toString());
        return headers;
    }

    private static HttpHeaders withoutToken(HttpHeaders user) {
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(user);
        headers.remove("X-CSRF-TOKEN");
        return headers;
    }
}
