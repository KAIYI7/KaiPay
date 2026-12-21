package com.lky.kaipay.security;

import org.junit.jupiter.api.Test;

import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

/** The shared password rules and the setup code's format. */
class InvitationCodeUnitTest {

    @Test void passwordRulesMatchTheOperatorCommand() {
        assertThat(PasswordRules.acceptable(null)).isFalse();
        assertThat(PasswordRules.acceptable("eleven-char")).isFalse();
        assertThat(PasswordRules.acceptable("twelve-chars")).isTrue();
        assertThat(PasswordRules.acceptable("x".repeat(72))).isTrue();
        assertThat(PasswordRules.acceptable("x".repeat(73))).isFalse();
        assertThat(PasswordRules.acceptable("ü".repeat(36))).as("72 UTF-8 bytes").isTrue();
        assertThat(PasswordRules.acceptable("ü".repeat(37))).as("74 UTF-8 bytes").isFalse();
        assertThat(PasswordRules.acceptable("twelve-chars\0")).isFalse();
    }

    @Test void aCodeIsShownInGroupsAndReadBackHoweverItIsTyped() {
        byte[] raw = HexFormat.of().parseHex("00112233445566778899aabbccddeeff");
        String shown = MerchantUserInvitations.format(raw);
        assertThat(shown).isEqualTo("0011-2233-4455-6677-8899-aabb-ccdd-eeff");
        byte[] hash = MerchantUserInvitations.codeHash(shown);
        assertThat(hash).hasSize(32);
        for (String typed : new String[]{"00112233445566778899aabbccddeeff", "0011 2233 4455 6677 8899 AABB CCDD EEFF",
                " 0011-2233-4455-6677-8899-aabb-ccdd-eeff\n"}) {
            assertThat(MerchantUserInvitations.codeHash(typed)).as(typed).isEqualTo(hash);
        }
        for (String wrong : new String[]{null, "", "0011", "00112233445566778899aabbccddeeff00", "g0112233445566778899aabbccddeeff",
                "0011_2233-4455-6677-8899-aabb-ccdd-eeff", "-".repeat(101)}) {
            assertThat(MerchantUserInvitations.codeHash(wrong)).as(String.valueOf(wrong)).isNull();
        }
    }
}
