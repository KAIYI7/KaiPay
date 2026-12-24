package com.lky.kaipay.integration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Where a payer may be led back to. */
class ReturnUrlOriginsUnitTest {
    private static ReturnUrlOrigins origins(String pageOrigin, String returnOrigins) {
        var environment = new MockEnvironment().withProperty("kaipay.checkout.page-origin", pageOrigin)
                .withProperty("kaipay.checkout.return-origins", returnOrigins).withProperty("server.address", "127.0.0.1")
                .withProperty("server.port", "28080").withProperty("kaipay.security.allowed-origins", pageOrigin);
        environment.setActiveProfiles("local");
        return new ReturnUrlOrigins(environment, new CheckoutPage(environment, new IntegrationProperties(false, true, List.of())));
    }
    private static ReturnUrlOrigins origins(String returnOrigins) { return origins("http://localhost:28081", returnOrigins); }

    @Test void nothingIsAllowedUnlessTheOperatorListsIt() {
        for (var off : List.of(origins("", ""), origins(" "))) {
            assertThat(off.enabled()).isFalse();
            assertThat(off.allows("http://127.0.0.1:28100/")).isFalse();
            assertThat(off.allows(null)).isFalse();
        }
        assertThatThrownBy(() -> origins("", "http://127.0.0.1:28100")).isInstanceOf(IllegalStateException.class).hasMessageContaining("requires kaipay.checkout.page-origin");
    }

    @Test void aSimplePathOnAListedOriginIsAllowed() {
        var origins = origins("http://127.0.0.1:28100, http://127.0.0.1:9");
        assertThat(origins.list()).containsExactly("http://127.0.0.1:28100", "http://127.0.0.1:9");
        for (String url : List.of("http://127.0.0.1:28100/", "http://127.0.0.1:28100/orders/paid", "http://127.0.0.1:9/a_b-c/", "http://127.0.0.1:9/" + "a".repeat(254))) {
            assertThat(origins.allows(url)).as(url).isTrue();
        }
        assertThat(origins.allows("http://127.0.0.1:9/" + "a".repeat(255))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "ORIGIN", "ORIGIN/?a=1", "ORIGIN/#a", "ORIGIN/a?reference=1", "ORIGIN/a/../b", "ORIGIN//evil.example", "ORIGIN/%2e", "ORIGIN/a ", " ORIGIN/a",
            "ORIGIN/a\n", "ORIGIN\\a", "ORIGIN@evil.example/", "ORIGIN.evil.example/", "ORIGIN0/", "http://user@127.0.0.1:28100/", "http://localhost:28100/",
            "http://127.1:28100/", "http://[::1]:28100/", "https://127.0.0.1:28100/", "HTTP://127.0.0.1:28100/", "javascript:alert(1)//http://127.0.0.1:28100/",
            "//127.0.0.1:28100/", "http://127.0.0.1/", "http://127.0.0.1:28101/", "http://evil.example/http://127.0.0.1:28100/"})
    void everyOtherAddressIsRefused(String template) {
        assertThat(origins("http://127.0.0.1:28100").allows(template.replace("ORIGIN", "http://127.0.0.1:28100"))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1:28080", "http://127.0.0.1:28081", "http://localhost:28100", "https://127.0.0.1:28100", "http://127.0.0.1:28100/", "http://127.0.0.1",
            "http://127.0.0.1:0", "http://127.0.0.1:65536", "http://shop.example", "*", "http://127.0.0.1:28100,", "http://127.0.0.1:28100,http://127.0.0.1:28100",
            "http://127.0.0.1:1,http://127.0.0.1:2,http://127.0.0.1:3,http://127.0.0.1:4,http://127.0.0.1:5"})
    void theOperatorsListTakesOnlyOtherPortsOfThisComputer(String configured) {
        assertThatThrownBy(() -> origins(configured)).isInstanceOf(IllegalStateException.class).hasMessageContaining("kaipay.checkout.return-origins");
    }
}
