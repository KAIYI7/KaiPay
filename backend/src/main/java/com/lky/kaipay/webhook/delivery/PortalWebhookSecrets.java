package com.lky.kaipay.webhook.delivery;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Calculates the signing secrets of callbacks that merchants set up in the portal from one master key, so no secret is
 * stored. A reference also names the master key it belongs to: with another master key nothing is signed.
 */
public final class PortalWebhookSecrets implements AutoCloseable {
    /** Starts the secret reference of every portal endpoint. The operator command may not use it. */
    public static final String REFERENCE_PREFIX = "portal-v1_";
    /** The dot keeps the file apart from the aliases of operator-enrolled endpoints. */
    static final String MASTER_FILE = "portal-master.key";
    private byte[] master;
    private final String check;

    private PortalWebhookSecrets(byte[] master) {
        this.master = master;
        this.check = master == null ? "" : HexFormat.of().formatHex(derive("kaipay-webhook-master-check-v1"), 0, 8);
    }

    static PortalWebhookSecrets none() { return new PortalWebhookSecrets(null); }

    /** Fails if the file is missing or others can read it: without it every event would end as a configuration error. */
    static PortalWebhookSecrets load(String directory) {
        if (directory == null || directory.isBlank()) {
            throw new IllegalStateException("The local-demo mode needs kaipay.webhooks.secret-directory");
        }
        Path root = Path.of(directory).toAbsolutePath().normalize();
        try {
            WebhookSecrets.restrictedPermissions(root);
            return new PortalWebhookSecrets(WebhookSecrets.readRestricted(root.resolve(MASTER_FILE)));
        } catch (IOException unusable) {
            throw new IllegalStateException("The local-demo mode needs " + MASTER_FILE + " in the secret directory: 32 random bytes that only its owner can read");
        }
    }

    public String reference(UUID keyId) { return REFERENCE_PREFIX + check + "_" + keyId; }

    /** Throws IllegalStateException if the reference was made with another master key. */
    public byte[] secret(UUID merchantId, UUID keyId, String reference) {
        if (!reference(keyId).equals(reference)) throw new IllegalStateException("Webhook signing key unavailable");
        return derive("kaipay-webhook-secret-v1\n" + merchantId + "\n" + keyId);
    }

    byte[] secret(WebhookClaim claim) { return secret(claim.merchantId(), claim.keyId(), claim.secretRef()); }

    private synchronized byte[] derive(String input) {
        if (master == null) throw new IllegalStateException("Webhook signing key unavailable");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(master, "HmacSHA256"));
            return mac.doFinal(input.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException impossible) { throw new IllegalStateException("Signing unavailable"); }
    }

    @Override public synchronized void close() {
        if (master != null) Arrays.fill(master, (byte) 0);
        master = null;
    }
}
