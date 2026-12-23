package com.lky.kaipay.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.security.ClientAddress;
import com.lky.kaipay.sharedstate.SharedLimits;
import com.lky.kaipay.sharedstate.SharedStateFixtures;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

class PayerFilterUnitTest {
    private final CheckoutToken token = CheckoutToken.create();

    private static PayerFilter filter(boolean enabled) { return filter(enabled, "", SharedLimits.NONE); }
    private static PayerFilter filter(boolean enabled, String trustedProxy, SharedLimits shared) {
        var environment = new MockEnvironment().withProperty("server.address", "127.0.0.1")
                .withProperty("kaipay.checkout.page-origin", enabled ? "http://localhost:1" : "")
                .withProperty("kaipay.security.allowed-origins", "http://localhost:1");
        environment.setActiveProfiles("local");
        return new PayerFilter(new CheckoutPage(environment, new IntegrationProperties(false, true, List.of())), new ObjectMapper(),
                new ClientAddress(trustedProxy), shared);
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

    @Test void theSessionOfACookieBesideTheTokenIsOutOfReach() throws Exception {
        var request = request("127.0.0.1");
        var session = request.getSession();
        request.setRequestedSessionId(session.getId());
        var reached = new AtomicInteger();
        filter(true).doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            var seen = (HttpServletRequest) req;
            assertThat(seen.getSession(false)).isNull();
            assertThatThrownBy(seen::getSession).isInstanceOf(IllegalStateException.class);
            assertThat(seen.getRequestedSessionId()).isNull();
            assertThat(seen.isRequestedSessionIdValid()).isFalse();
            reached.incrementAndGet();
        });
        assertThat(reached).hasValue(1);
        assertThat(request.getSession(false)).isSameAs(session);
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

    @Test void severalInstancesCountTogetherByTheAddressThatTheProxySaw() throws Exception {
        var budgets = new ArrayList<SharedLimits.Budget>();
        var answer = new AtomicReference<>(Duration.ofSeconds(7));
        var filter = filter(true, "127.0.0.1", (window, taken) -> {
            assertThat(window).isEqualTo(Duration.ofMinutes(1));
            budgets.addAll(taken);
            if (answer.get() == null) throw SharedStateFixtures.outage();
            return answer.get();
        });
        var request = request("127.0.0.1");
        request.addHeader("X-KaiPay-Client-Address", "192.0.2.7");
        var refused = new MockHttpServletResponse();
        filter.doFilter(request, refused, (req, res) -> fail("used up on another instance"));
        assertThat(refused.getStatus()).isEqualTo(429);
        assertThat(refused.getHeader("Retry-After")).isEqualTo("7");
        assertThat(budgets).containsExactly(new SharedLimits.Budget("payer:total", 2000), new SharedLimits.Budget("payer:peer:192.0.2.7", 240));

        // Nobody knows the shared count: the count of this instance decides, so a payer can still pay.
        answer.set(null);
        var other = request("127.0.0.1");
        other.addHeader("X-KaiPay-Client-Address", "192.0.2.8");
        var admitted = new MockHttpServletResponse();
        filter.doFilter(other, admitted, (req, res) -> { });
        assertThat(admitted.getStatus()).isEqualTo(200);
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
