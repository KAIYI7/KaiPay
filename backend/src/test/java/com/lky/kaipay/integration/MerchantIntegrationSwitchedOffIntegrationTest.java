package com.lky.kaipay.integration;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

import java.security.MessageDigest;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The default configuration: a key left over from a time when the switch was on must not work, but can be revoked. */
class MerchantIntegrationSwitchedOffIntegrationTest extends AbstractMerchantIntegrationTest {
    @Test void switchedOffKeysDoNotWorkAndNoneCanBeMade() throws Exception {
        UUID user = jdbc.queryForObject("SELECT user_id FROM demo_merchant_memberships WHERE merchant_id = ?", UUID.class, shop.merchantId());
        UUID integration = UUID.randomUUID();
        byte[] secret = new byte[32];
        jdbc.update("INSERT INTO merchant_integrations VALUES (?, ?, ?, ?, now())", integration, shop.merchantId(), shop.customerId(), user);
        jdbc.update("INSERT INTO merchant_integration_keys (key_id, integration_id, secret_sha256, created_by, created_at) "
                + "VALUES ('m_0123456789abcdef', ?, ?, ?, now())", integration, MessageDigest.getInstance("SHA-256").digest(secret), user);
        String credential = "kp_int_m_0123456789abcdef." + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);

        assertThat(get(credential, UUID.randomUUID()).statusCode()).isEqualTo(401);
        assertThat(put(credential, UUID.randomUUID(), 100).statusCode()).isEqualTo(401);
        // Payer links are switched off too: the routes answer as if no link had ever existed.
        assertThat(machine("GET", "/v1/checkout", CheckoutToken.create().text(), null).statusCode()).isEqualTo(404);
        assertThat(machine("POST", "/v1/checkout/pay", CheckoutToken.create().text(), null).statusCode()).isEqualTo(404);
        assertThat(settings(shopUser).path("enabled").asBoolean()).isFalse();
        var refused = browser(HttpMethod.POST, KEYS, null, shopUser);
        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(refused.getBody()).contains("switched off");
        assertThat(revoke(shopUser, "m_0123456789abcdef").getStatusCode().value()).isEqualTo(200);
        assertThat(count("merchant_integration_keys WHERE revoked_at IS NULL")).isZero();
    }

    @Test void switchedOffCallbacksSendNothingAndCanBeDisabled() throws Exception {
        UUID user = jdbc.queryForObject("SELECT user_id FROM demo_merchant_memberships WHERE merchant_id = ?", UUID.class, shop.merchantId());
        UUID endpoint = UUID.randomUUID();
        UUID key = UUID.randomUUID();
        String reference = "portal-v1_0123456789abcdef_" + key;
        jdbc.update("INSERT INTO merchant_webhook_endpoints (id, merchant_id, url, hostname, path, pins, key_id, secret_ref, state, created_by, reason_code) "
                + "VALUES (?, ?, 'http://127.0.0.1:9/hook', '127.0.0.1', '/hook', ARRAY['127.0.0.1'], ?, ?, 'ACTIVE', 'test', 'TEST')",
                endpoint, shop.merchantId(), key, reference);
        jdbc.update("INSERT INTO merchant_webhook_requests (id, merchant_id, url, state, requested_by, requested_at, decided_by, decided_at, key_id, secret_ref, endpoint_id) "
                + "VALUES (?, ?, 'http://127.0.0.1:9/hook', 'ACTIVATED', ?, now(), ?, now(), ?, ?, ?)", UUID.randomUUID(), shop.merchantId(), user, user, key, reference, endpoint);
        UUID payment = UUID.randomUUID();
        jdbc.update("INSERT INTO payments (id, merchant_id, customer_id, amount_cents, currency, status, idempotency_key) VALUES (?, ?, ?, 1, 'MYR', 'AUTHORIZED', ?)",
                payment, shop.merchantId(), shop.customerId(), payment.toString());
        jdbc.update("INSERT INTO merchant_webhook_deliveries (id, event_id, merchant_id, endpoint_id, notification_key, event_type, event_version, payment_id, occurred_at, "
                + "payload, state, next_attempt_at, expires_at) VALUES (gen_random_uuid(), gen_random_uuid(), ?, ?, ?, 'payment.authorized', 1, ?, now(), '{}', 'PENDING', "
                + "now(), now() + interval '1 day')", shop.merchantId(), endpoint, "authorization:" + payment, payment);
        org.awaitility.Awaitility.await().during(java.time.Duration.ofMillis(2500)).atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(count("merchant_webhook_deliveries WHERE state = 'PENDING' AND attempts = 0 AND merchant_id = '" + shop.merchantId() + "'")).isEqualTo(1));
        String callback = SETTINGS + "/callback";
        var settings = data(browser(HttpMethod.GET, callback, null, shopUser));
        assertThat(settings.path("enabled").asBoolean()).isFalse();
        assertThat(settings.path("rotatableUrl").isNull()).isTrue();
        assertThat(settings.path("allowedOrigins")).isEmpty();
        for (String action : java.util.List.of("/test", "/rotate", "/secret", "/activate")) {
            var refused = browser(HttpMethod.POST, callback + action, null, shopUser);
            assertThat(refused.getStatusCode().value()).as(action).isEqualTo(409);
            assertThat(refused.getBody()).as(action).contains("switched off");
        }
        assertThat(browser(HttpMethod.POST, callback, java.util.Map.of("url", "http://127.0.0.1:9/hook"), shopUser).getStatusCode().value()).isEqualTo(409);
        assertThat(data(browser(HttpMethod.POST, callback + "/disable", null, shopUser)).path("state").asText()).isEqualTo("DISABLED");
        assertThat(count("merchant_webhook_endpoints WHERE state = 'ACTIVE' AND id = '" + endpoint + "'")).isZero();
        assertThat(count("merchant_webhook_tests")).isZero();
    }

    @Test void aSwitchedOffReturnAddressCanOnlyBeRemoved() {
        UUID user = jdbc.queryForObject("SELECT user_id FROM demo_merchant_memberships WHERE merchant_id = ?", UUID.class, shop.merchantId());
        jdbc.update("INSERT INTO merchant_return_urls (id, merchant_id, url, state, requested_by, requested_at, decided_by, decided_at) "
                + "VALUES (gen_random_uuid(), ?, 'http://127.0.0.1:9/', 'APPROVED', ?, now(), ?, now())", shop.merchantId(), user, user);
        String address = SETTINGS + "/return-url";
        var settings = data(browser(HttpMethod.GET, address, null, shopUser));
        assertThat(settings.path("enabled").asBoolean()).isFalse();
        assertThat(settings.path("shown").asBoolean()).isFalse();
        assertThat(settings.path("allowedOrigins")).isEmpty();
        assertThat(settings.path("approved").path("url").asText()).isEqualTo("http://127.0.0.1:9/");
        var refused = browser(HttpMethod.POST, address, java.util.Map.of("url", "http://127.0.0.1:9/other"), shopUser);
        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(refused.getBody()).contains("RETURN_URLS_SWITCHED_OFF");
        assertThat(data(browser(HttpMethod.POST, address + "/" + settings.path("approved").path("id").asText() + "/remove", null, shopUser)).path("state").asText()).isEqualTo("REMOVED");
    }
}
