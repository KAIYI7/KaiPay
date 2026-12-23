package com.lky.kaipay.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

class PayerFilterUnitTest {
    private final CheckoutToken token = CheckoutToken.create();

    private static PayerFilter filter(boolean enabled) {
        var environment = new MockEnvironment().withProperty("server.address", "127.0.0.1")
                .withProperty("kaipay.checkout.page-origin", enabled ? "http://localhost:1" : "")
                .withProperty("kaipay.security.allowed-origins", "http://localhost:1");
        environment.setActiveProfiles("local");
        return new PayerFilter(new CheckoutPage(environment, new IntegrationProperties(false, true, List.of())), new ObjectMapper());
    }
    private MockHttpServletRequest request(String address) {
        var request = new MockHttpServletRequest("GET", "/v1/checkout");
        request.setRemoteAddr(address);
        request.addHeader("Authorization", "Bearer " + token.text());
        return request;
    }

    @Test void theTokenIsThePrincipalForThisRequestOnly() throws Exception {
        var request = request("127.0.0.1");
        filter(true).doFilter(request, new MockHttpServletResponse(), (req, res) ->
                assertThat(((CheckoutToken) SecurityContextHolder.getContext().getAuthentication().getPrincipal()).digest()).isEqualTo(token.digest()));
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(request.getSession(false)).isNull();
    }

    @Test void switchedOffAnswersLikeALinkThatDoesNotExist() throws Exception {
        var response = new MockHttpServletResponse();
        filter(false).doFilter(request("127.0.0.1"), response, (req, res) -> fail("switched off"));
        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getContentAsString()).contains("CHECKOUT_NOT_FOUND").doesNotContain(token.text());
    }

    @Test void oneAddressMayAsk240TimesAMinuteAndUselessTokensCountToo() throws Exception {
        var filter = filter(true);
        var calls = new AtomicInteger();
        for (int i = 0; i < 241; i++) {
            var request = request("127.0.0.1");
            if (i % 2 == 0) request.removeHeader("Authorization");
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> calls.incrementAndGet());
            assertThat(response.getStatus()).isEqualTo(i == 240 ? 429 : i % 2 == 0 ? 404 : 200);
            if (i == 240) assertThat(Integer.parseInt(response.getHeader("Retry-After"))).isBetween(1, 60);
        }
        assertThat(calls).hasValue(120);
        var elsewhere = new MockHttpServletResponse();
        filter.doFilter(request("127.0.0.2"), elsewhere, (req, res) -> { });
        assertThat(elsewhere.getStatus()).isEqualTo(200);
    }

    @Test void fourRequestsRunAtATime() throws Exception {
        var filter = filter(true);
        var inside = new CountDownLatch(4);
        var leave = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(4)) {
            for (int i = 0; i < 4; i++) {
                threads.submit(() -> {
                    filter.doFilter(request("127.0.0.1"), new MockHttpServletResponse(), (req, res) -> {
                        inside.countDown();
                        try { leave.await(10, TimeUnit.SECONDS); } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
                    });
                    return null;
                });
            }
            assertThat(inside.await(10, TimeUnit.SECONDS)).isTrue();
            var fifth = new MockHttpServletResponse();
            filter.doFilter(request("127.0.0.1"), fifth, (req, res) -> fail("a fifth request"));
            assertThat(fifth.getStatus()).isEqualTo(429);
            leave.countDown();
        }
        var next = new MockHttpServletResponse();
        filter.doFilter(request("127.0.0.1"), next, (req, res) -> { });
        assertThat(next.getStatus()).isEqualTo(200);
    }
}
