package com.lky.kaipay.onboarding;

import com.lky.kaipay.outbox.service.OutboxEventPublisher;
import com.lky.kaipay.security.SecurityHttpFixtures;
import com.lky.kaipay.security.SecurityHttpFixtures.Account;
import com.lky.kaipay.webhook.delivery.LocalWebhookReceiver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The whole way an outside system takes, with nothing set up by an operator except the two administrators. */
class OnboardedIntegrationFlowIntegrationTest extends AbstractOnboardingIntegrationTest {
    private static final LocalWebhookReceiver RECEIVER = LocalWebhookReceiver.SHARED;
    @Autowired private OutboxEventPublisher publisher;
    @LocalServerPort private int port;

    @DynamicPropertySource static void switches(DynamicPropertyRegistry registry) {
        registry.add("kaipay.integrations.merchant-managed", () -> true);
        registry.add("kaipay.checkout.page-origin", () -> "http://localhost:28081");
        RECEIVER.configure(registry);
    }

    @AfterEach void deleteIntegration() {
        jdbc.update("DELETE FROM merchant_webhook_tests");
        jdbc.update("DELETE FROM merchant_webhook_requests");
        String endpoints = "(SELECT id FROM merchant_webhook_endpoints WHERE merchant_id IN (SELECT merchant_id FROM merchant_integrations))";
        jdbc.update("DELETE FROM merchant_webhook_attempts WHERE delivery_id IN (SELECT id FROM merchant_webhook_deliveries WHERE endpoint_id IN " + endpoints + ")");
        jdbc.update("DELETE FROM merchant_webhook_deliveries WHERE endpoint_id IN " + endpoints);
        jdbc.update("DELETE FROM merchant_webhook_endpoints WHERE id IN " + endpoints);
        String payments = "(SELECT id FROM payments WHERE merchant_id IN (SELECT merchant_id FROM merchant_integrations))";
        jdbc.update("DELETE FROM consumed_events WHERE payment_id IN " + payments);
        jdbc.update("DELETE FROM simulated_authorization_operations WHERE payment_id IN " + payments);
        jdbc.update("DELETE FROM integration_checkouts");
        jdbc.update("DELETE FROM merchant_integration_keys");
        jdbc.update("DELETE FROM merchant_integrations");
    }

    @Test void fromTheInvitationToASignedResult() throws Exception {
        String code = data(post("/v1/admin/invitations", Map.of("username", "outside.shop"), firstAdmin)).path("setupCode").asText();
        String password = "chosen-by-the-person-1";
        assertThat(accept("outside.shop", code, password).getStatusCode().value()).isEqualTo(204);
        UUID id = jdbc.queryForObject("SELECT id FROM demo_users WHERE username = 'outside.shop'", UUID.class);
        Account account = new Account(id, "outside.shop", password);
        User shop = new User(account, security().login(account).headers());

        Seen application = recommended(shop, MATCHING);
        String merchant = data(decide("approve", application, null, secondAdmin)).path("merchantId").asText();
        assertThat(merchant).isNotEmpty();
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(shop.headers());
        headers.set("X-Merchant-Id", merchant);
        User owner = new User(account, headers);
        String credential = data(post("/v1/merchant-integration/keys", null, owner)).path("credential").asText();

        RECEIVER.reset();
        String callback = "/v1/merchant-integration/callback";
        String request = data(post(callback, Map.of("url", RECEIVER.origin() + "/events"), owner)).path("id").asText();
        data(post("/v1/admin/callbacks/" + request + "/approve", null, firstAdmin));
        var secret = data(post(callback + "/secret", null, owner));
        RECEIVER.trust(secret.path("keyId").asText(), secret.path("secret").asText());
        assertThat(data(post(callback + "/activate", null, owner)).path("activated").asBoolean()).isTrue();

        String path = "/v1/integrations/payments/" + UUID.randomUUID();
        var created = machine("PUT", path, credential, "{\"amountCents\":863,\"currency\":\"MYR\"}");
        assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
        await().atMost(Duration.ofSeconds(45)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() -> {
            publisher.publishPendingEvents();
            assertThat(mapper.readTree(machine("GET", path, credential, null).body()).path("data").path("status").asText())
                    .isEqualTo("AUTHORIZED");
        });
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(RECEIVER.events()).hasSize(1));
        var event = RECEIVER.events().getFirst();
        assertThat(event.genuine()).isTrue();
        assertThat(event.path()).isEqualTo("/events");
        assertThat(event.json().path("type").asText()).isEqualTo("payment.authorized");
        assertThat(event.json().path("merchant_id").asText()).isEqualTo(merchant);
        String payment = mapper.readTree(created.body()).path("data").path("paymentId").asText();
        assertThat(event.json().path("data")).isEqualTo(mapper.readTree("{\"payment_id\":\"" + payment
                + "\",\"amount_cents\":863,\"currency\":\"MYR\",\"status\":\"AUTHORIZED\"}"));

        // The same with a payer in between: nothing exists or is sent until Pay.
        String reference = UUID.randomUUID().toString();
        var opened = machine("PUT", "/v1/integrations/checkouts/" + reference, credential, "{\"amountCents\":4800,\"currency\":\"MYR\"}");
        assertThat(opened.statusCode()).as(opened.body()).isEqualTo(200);
        String token = mapper.readTree(opened.body()).path("data").path("checkoutUrl").asText().split("#")[1];
        assertThat(payer("GET", "", token).path("state").asText()).isEqualTo("READY");
        publisher.publishPendingEvents();
        assertThat(machine("GET", "/v1/integrations/payments/" + reference, credential, null).statusCode()).isEqualTo(404);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payments WHERE merchant_id = ?::uuid", Long.class, merchant)).isEqualTo(1);
        assertThat(RECEIVER.events()).hasSize(1);

        assertThat(payer("POST", "/pay", token).path("state").asText()).isEqualTo("PROCESSING");
        await().atMost(Duration.ofSeconds(45)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() -> {
            publisher.publishPendingEvents();
            assertThat(payer("GET", "", token).path("state").asText()).isEqualTo("APPROVED");
        });
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(RECEIVER.events()).hasSize(2));
        var paid = mapper.readTree(machine("GET", "/v1/integrations/payments/" + reference, credential, null).body()).path("data");
        assertThat(paid.path("status").asText()).isEqualTo("AUTHORIZED");
        assertThat(RECEIVER.events().getLast().genuine()).isTrue();
        assertThat(RECEIVER.events().getLast().json().path("data").path("payment_id")).isEqualTo(paid.path("paymentId"));
    }

    private com.fasterxml.jackson.databind.JsonNode payer(String method, String path, String token) throws Exception {
        var answer = machine(method, "/v1/checkout" + path, token, null);
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
        return mapper.readTree(answer.body()).path("data");
    }

    private ResponseEntity<String> accept(String username, String code, String password) {
        var browser = new SecurityHttpFixtures.Browser();
        security().refresh(browser);
        HttpHeaders headers = browser.headers();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        var form = new org.springframework.util.LinkedMultiValueMap<String, String>();
        form.add("username", username);
        form.add("code", code);
        form.add("password", password);
        return http.exchange("/v1/auth/accept-invitation", HttpMethod.POST, new HttpEntity<>(form, headers), String.class);
    }

    /** Without the shared test client, which would add a session cookie. */
    private HttpResponse<String> machine(String method, String path, String credential, String body) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + credential).header("Content-Type", "application/json")
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                    .build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
