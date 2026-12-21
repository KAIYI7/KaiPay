package com.lky.kaipay.security;

import java.nio.charset.StandardCharsets;

/** The one password policy, for the operator command and for accepting an invitation. BCrypt reads at most 72 bytes. */
public final class PasswordRules {
    public static final String DESCRIPTION = "at least 12 characters and at most 72 UTF-8 bytes, without NUL characters";

    private PasswordRules() {}

    public static boolean acceptable(CharSequence password) {
        if (password == null || password.length() < 12) return false;
        String value = password.toString();
        return value.indexOf('\0') < 0 && value.getBytes(StandardCharsets.UTF_8).length <= 72;
    }
}
