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
        assertThat(settings(shopUser).path("enabled").asBoolean()).isFalse();
        var refused = browser(HttpMethod.POST, KEYS, null, shopUser);
        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(refused.getBody()).contains("switched off");
        assertThat(revoke(shopUser, "m_0123456789abcdef").getStatusCode().value()).isEqualTo(200);
        assertThat(count("merchant_integration_keys WHERE revoked_at IS NULL")).isZero();
    }
}
