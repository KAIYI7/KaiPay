package com.lky.kaipay.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.AbstractPostgresIntegrationTest;
import com.lky.kaipay.merchant.service.MerchantLifecycleService;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.Attribution;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.MerchantRef;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Two merchants made as onboarding makes them, each with one signed-in user, and a machine client without cookies. */
abstract class AbstractMerchantIntegrationTest extends AbstractPostgresIntegrationTest {
    static final String SETTINGS = "/v1/merchant-integration";
    static final String KEYS = SETTINGS + "/keys";
    private static final String PREFIX = "Integration key test ";

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired MerchantLifecycleService lifecycle;
    @LocalServerPort int port;

    MerchantRef shop;
    MerchantRef other;
    HttpHeaders shopUser;
    HttpHeaders otherUser;

    @BeforeEach void signIn() {
        shop = lifecycle.create(PREFIX + "shop", new Attribution("test", "TEST"));
        other = lifecycle.create(PREFIX + "other", new Attribution("test", "TEST"));
        shopUser = security().merchantHeaders(shop.merchantId());
        otherUser = security().merchantHeaders(other.merchantId());
    }

    @AfterEach void deleteMerchants() {
        String mine = "(SELECT id FROM merchants WHERE name LIKE '" + PREFIX + "%')";
        jdbc.update("DELETE FROM merchant_webhook_tests");
        jdbc.update("DELETE FROM merchant_webhook_requests");
        jdbc.update("UPDATE merchant_webhook_deliveries SET state = 'CANCELLED', current_attempt_id = NULL, claim_deadline = NULL, "
                + "next_attempt_at = NULL, delivered_at = NULL WHERE merchant_id IN " + mine);
        jdbc.update("DELETE FROM merchant_webhook_attempts WHERE delivery_id IN (SELECT id FROM merchant_webhook_deliveries WHERE merchant_id IN " + mine + ")");
        jdbc.update("DELETE FROM merchant_webhook_deliveries WHERE merchant_id IN " + mine);
        jdbc.update("DELETE FROM merchant_webhook_endpoints WHERE merchant_id IN " + mine);
        jdbc.update("DELETE FROM merchant_return_urls");
        jdbc.update("DELETE FROM integration_checkouts");
        jdbc.update("DELETE FROM merchant_integration_keys");
        jdbc.update("DELETE FROM merchant_integrations");
        jdbc.update("DELETE FROM payment_events_outbox WHERE aggregate_id IN (SELECT id::text FROM payments WHERE merchant_id IN " + mine + ")");
        jdbc.update("DELETE FROM ledger_entries WHERE journal_id IN (SELECT id FROM journals WHERE merchant_id IN " + mine + ")");
        for (String table : List.of("journals", "accounts", "refunds", "idempotency_records", "payments", "customers",
                "merchant_status_events", "demo_merchant_memberships")) {
            jdbc.update("DELETE FROM " + table + " WHERE merchant_id IN " + mine);
        }
        jdbc.update("DELETE FROM merchants WHERE name LIKE '" + PREFIX + "%'");
    }

    ResponseEntity<String> browser(HttpMethod method, String path, Object body, HttpHeaders user, String... extra) {
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(user);
        headers.setContentType(MediaType.APPLICATION_JSON);
        for (int i = 0; i < extra.length; i += 2) headers.set(extra[i], extra[i + 1]);
        return http.exchange(path, method, new HttpEntity<>(body, headers), String.class);
    }

    ResponseEntity<String> pay(HttpHeaders user, MerchantRef merchant, String key) {
        return browser(HttpMethod.POST, "/v1/payments", Map.of("amountCents", 1_000, "currency", "MYR",
                "customerId", merchant.customerId().toString()), user, "Idempotency-Key", key);
    }

    JsonNode createKey(HttpHeaders user) {
        var created = browser(HttpMethod.POST, KEYS, null, user);
        assertThat(created.getStatusCode().value()).as(created.getBody()).isEqualTo(201);
        return data(created);
    }

    ResponseEntity<String> revoke(HttpHeaders user, String keyId) {
        return browser(HttpMethod.POST, KEYS + "/" + keyId + "/revoke", null, user);
    }

    JsonNode settings(HttpHeaders user) {
        return data(browser(HttpMethod.GET, SETTINGS, null, user));
    }

    HttpResponse<String> put(String credential, UUID reference, long amount) {
        return machine("PUT", "/v1/integrations/payments/" + reference, credential,
                "{\"amountCents\":" + amount + ",\"currency\":\"MYR\"}");
    }

    HttpResponse<String> get(String credential, UUID reference) {
        return machine("GET", "/v1/integrations/payments/" + reference, credential, null);
    }

    HttpResponse<String> machine(String method, String path, String credential, String body) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + credential).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    JsonNode json(String body) {
        try {
            return mapper.readTree(body);
        } catch (Exception unreadable) {
            throw new AssertionError(unreadable);
        }
    }

    JsonNode data(ResponseEntity<String> response) {
        assertThat(response.getStatusCode().is2xxSuccessful()).as(response.getBody()).isTrue();
        return json(response.getBody()).path("data");
    }

    long count(String fromWhere) {
        return jdbc.queryForObject("SELECT count(*) FROM " + fromWhere, Long.class);
    }
}
