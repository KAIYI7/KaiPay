package com.lky.kaipay.integration;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;

/** The secret part of a payer's link: 32 random bytes. KaiPay keeps only their SHA-256. */
record CheckoutToken(String text, byte[] digest) {
    private static final SecureRandom RANDOM = new SecureRandom();

    static CheckoutToken create() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return new CheckoutToken(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), sha256(bytes));
    }

    /** Empty unless the text is the one spelling that create() gives to 32 bytes. */
    static Optional<CheckoutToken> read(String text) {
        if (!text.matches("[A-Za-z0-9_-]{43}")) return Optional.empty();
        byte[] bytes = Base64.getUrlDecoder().decode(text);
        if (!Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(text)) return Optional.empty();
        return Optional.of(new CheckoutToken(text, sha256(bytes)));
    }

    private static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by every Java platform", impossible);
        }
    }

    @Override public String toString() { return "CheckoutToken[redacted]"; }
}
