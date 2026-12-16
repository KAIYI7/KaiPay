package com.lky.kaipay.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Arguments are checked before the password prompt, and a test has no terminal, so accepted arguments stop there. */
class DemoAccountCliUnitTest {

    private static final String MERCHANT = "11111111-1111-1111-1111-111111111111";

    @Test
    void aMerchantUserMayHaveNoMerchantYet() {
        for (String arguments : new String[]{"provision demo.applicant MERCHANT", "provision demo.alice MERCHANT " + MERCHANT, "provision operator.alice ADMIN"}) {
            assertThatThrownBy(() -> DemoAccountCli.main(arguments.split(" "))).as(arguments)
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("interactive terminal");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"provision", "provision demo.alice", "provision demo.alice OWNER", "provision demo.alice merchant", "provision demo.alice " + MERCHANT,
            "provision operator.alice ADMIN " + MERCHANT, "rotate demo.alice MERCHANT", "remove demo.alice", "provision a MERCHANT"})
    void otherArgumentsAreRefused(String arguments) {
        assertThatThrownBy(() -> DemoAccountCli.main(arguments.split(" "))).isInstanceOf(IllegalArgumentException.class);
    }
}
