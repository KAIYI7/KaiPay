package com.lky.kaipay.webhook.delivery;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;

public final class WebhookSigner {
    private WebhookSigner() {}
    /** What a receiver answers to a test event to show that it has the secret. Its prefix keeps it from being an event signature. */
    public static String proof(byte[] secret, UUID keyId, String challenge) {
        return "v1=" + hmac(secret, "test-v1\n" + keyId + "\n" + challenge, new byte[0]);
    }
    public static String sign(byte[] secret, UUID keyId, long timestamp, byte[] body) {
        if (secret.length != 32 || timestamp < 0 || body.length > 4096) throw new IllegalArgumentException("Invalid signing input");
        return "t=" + timestamp + ",kid=" + keyId + ",v1=" + hmac(secret, "v1\n" + keyId + "\n" + timestamp + "\n", body);
    }
    private static String hmac(byte[] secret, String prefix, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update(prefix.getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException("Signing unavailable"); }
    }
}
