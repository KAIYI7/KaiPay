package com.lky.kaipay.onboarding;

import com.lky.kaipay.outbox.service.OutboxEventPublisher;
import com.lky.kaipay.security.SecurityHttpFixtures;
import com.lky.kaipay.security.SecurityHttpFixtures.Account;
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
    @Autowired private OutboxEventPublisher publisher;
    @LocalServerPort private int port;

    @DynamicPropertySource static void switches(DynamicPropertyRegistry registry) {
        registry.add("kaipay.integrations.merchant-managed", () -> true);
    }

    @AfterEach void deleteIntegration() {
        String payments = "(SELECT id FROM payments WHERE merchant_id IN (SELECT merchant_id FROM merchant_integrations))";
        jdbc.update("DELETE FROM consumed_events WHERE payment_id IN " + payments);
        jdbc.update("DELETE FROM simulated_authorization_operations WHERE payment_id IN " + payments);
        jdbc.update("DELETE FROM merchant_integration_keys");
        jdbc.update("DELETE FROM merchant_integrations");
    }

    @Test void inviteApplyApproveCreateAKeyAndAuthorizeAPayment() throws Exception {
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
        String credential = data(post("/v1/merchant-integration/keys", null, new User(account, headers))).path("credential").asText();

        String path = "/v1/integrations/payments/" + UUID.randomUUID();
        var created = machine("PUT", path, credential, "{\"amountCents\":863,\"currency\":\"MYR\"}");
        assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
        await().atMost(Duration.ofSeconds(45)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() -> {
            publisher.publishPendingEvents();
            assertThat(mapper.readTree(machine("GET", path, credential, null).body()).path("data").path("status").asText())
                    .isEqualTo("AUTHORIZED");
        });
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
