package com.lky.kaipay.integration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The page needs no sign-in, so anything but the reviewed local setup must stop the start. */
class CheckoutPageUnitTest {
    private static final String ORIGIN = "http://localhost:28081";

    private static MockEnvironment local(String origin) {
        var environment = new MockEnvironment().withProperty("kaipay.checkout.page-origin", origin)
                .withProperty("server.address", "127.0.0.1").withProperty("kaipay.security.allowed-origins", "http://127.0.0.1:28081," + origin);
        environment.setActiveProfiles("local");
        return environment;
    }
    private static CheckoutPage page(MockEnvironment environment, boolean merchantManaged) {
        return new CheckoutPage(environment, new IntegrationProperties(false, merchantManaged, List.of()));
    }

    @Test void isOffWithoutAnAddressAndOtherwiseLinksToIt() {
        assertThat(page(new MockEnvironment(), false).enabled()).isFalse();
        assertThat(page(new MockEnvironment().withProperty("kaipay.checkout.page-origin", " "), false).enabled()).isFalse();
        var page = page(local(ORIGIN), true);
        var token = CheckoutToken.create();
        assertThat(page.enabled()).isTrue();
        assertThat(page.link(token)).isEqualTo(ORIGIN + "/pay#" + token.text());
    }

    /** The last character carries two unused bits, so four texts decode to the same bytes. Only one of them is the link. */
    @Test void aLinkHasOneSpelling() {
        var token = CheckoutToken.create();
        assertThat(CheckoutToken.read(token.text()).orElseThrow().digest()).isEqualTo(token.digest());
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        char next = alphabet.charAt(alphabet.indexOf(token.text().charAt(42)) + 1);
        for (String other : List.of(token.text().substring(0, 42) + next, token.text() + "=", token.text().substring(1), " " + token.text(), "")) {
            assertThat(CheckoutToken.read(other)).as(other).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1:28081", "https://localhost:28081", "http://localhost", "http://localhost:28081/",
            "http://localhost:0", "http://localhost:65536", "http://localhost:28081,http://localhost:28082", "http://pay.example:80", "*"})
    void refusesAnyOtherAddress(String origin) {
        assertThatThrownBy(() -> page(local(origin), true)).isInstanceOf(IllegalStateException.class).hasMessageContaining("exactly");
    }

    @Test void refusesToStartWithoutTheLocalSetup() {
        var deployed = local(ORIGIN);
        deployed.setActiveProfiles("prod");
        assertThatThrownBy(() -> page(deployed, true)).hasMessageContaining("local profile");
        assertThatThrownBy(() -> page(local(ORIGIN).withProperty("server.address", "0.0.0.0"), true)).hasMessageContaining("loopback");
        assertThatThrownBy(() -> page(local(ORIGIN), false)).hasMessageContaining("merchant-managed");
        assertThatThrownBy(() -> page(local(ORIGIN).withProperty("kaipay.security.allowed-origins", "http://localhost:280811"), true))
                .hasMessageContaining("allowed-origins");
    }
}
