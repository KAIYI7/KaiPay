package com.lky.kaipay.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.security.ClientAddress;
import com.lky.kaipay.sharedstate.SharedLimits;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

class IntegrationAuthenticationFilterTest {
    final byte[] secret = new byte[32];
    final IntegrationProperties.Binding binding;
    final String token;
    IntegrationAuthenticationFilterTest() throws Exception {
        new SecureRandom().nextBytes(secret);
        binding = new IntegrationProperties.Binding(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), true,
                List.of(new IntegrationProperties.Key("fixture", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret)))));
        token = "Bearer kp_int_fixture." + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }
    IntegrationAuthenticationFilter filter(boolean enabled) {
        return new IntegrationAuthenticationFilter(new IntegrationProperties(enabled, false, List.of(binding)),
                (keyId, digest) -> fail("portal keys are switched off"), new ObjectMapper(), new ClientAddress(""), SharedLimits.NONE);
    }
    MockHttpServletRequest request(String method) {
        var request = new MockHttpServletRequest(method, "/v1/integrations/payments/" + UUID.randomUUID());
        request.setRemoteAddr("127.0.0.1"); request.addHeader("Authorization", token); return request;
    }
    @Test void disabledAndMixedCredentialsFailWithoutLeakingOrCreatingSessions() throws Exception {
        var disabled = filter(false); var response = new MockHttpServletResponse(); var request = request("GET");
        disabled.doFilter(request, response, (req, res) -> fail("disabled feature dispatched"));
        assertThat(response.getStatus()).isEqualTo(401); assertThat(response.getHeader("WWW-Authenticate")).isEqualTo("Bearer");
        assertThat(response.getContentAsString()).doesNotContain(token); assertThat(request.getSession(false)).isNull();
        var enabled = filter(true);
        for (String value : List.of(token + "=", token + ", " + token, "Basic invalid", "Bearer kp_int_fixture." + "_".repeat(43))) {
            request = request("GET"); request.removeHeader("Authorization"); request.addHeader("Authorization", value);
            response = new MockHttpServletResponse(); enabled.doFilter(request, response, (req, res) -> fail("invalid credential dispatched"));
            assertThat(response.getStatus()).isEqualTo(401);
        }
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }
    @Test void theTwoSwitchesWorkIndependently() throws Exception {
        var portal = new IntegrationKeyStore.MerchantBinding(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        for (boolean operator : List.of(false, true)) for (boolean merchants : List.of(false, true)) {
            var filter = new IntegrationAuthenticationFilter(new IntegrationProperties(operator, merchants, List.of(binding)),
                    (keyId, digest) -> keyId.equals("m_portal") ? Optional.of(portal) : Optional.empty(), new ObjectMapper(), new ClientAddress(""), SharedLimits.NONE);
            for (boolean portalKey : List.of(false, true)) {
                var request = request("GET"); var response = new MockHttpServletResponse(); var seen = new ArrayList<>();
                if (portalKey) {
                    request.removeHeader("Authorization"); request.addHeader("Authorization", token.replace("fixture", "m_portal"));
                }
                filter.doFilter(request, response, (req, res) ->
                        seen.add(SecurityContextHolder.getContext().getAuthentication().getPrincipal()));
                boolean allowed = portalKey ? merchants : operator;
                assertThat(response.getStatus()).as(operator + " " + merchants + " " + portalKey).isEqualTo(allowed ? 200 : 401);
                assertThat(seen).isEqualTo(allowed ? List.of(portalKey ? portal : binding) : List.of());
            }
        }
    }
    @Test void cookieAloneCannotAuthorizeMachineRequests() throws Exception {
        var enabled = filter(true);
        for (String value : List.of("", "Bearer kp_int_fixture." + "_".repeat(43))) {
            var request = request("GET"); request.removeHeader("Authorization");
            if (!value.isEmpty()) request.addHeader("Authorization", value);
            request.addHeader("Cookie", "CF_Authorization=synthetic-cookie");
            var response = new MockHttpServletResponse();
            enabled.doFilter(request, response, (req, res) -> fail("invalid credential dispatched"));
            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(response.getContentAsString()).doesNotContain("synthetic-cookie", value.isEmpty() ? "Bearer " : value);
        }
    }
    @Test void perBindingPutAndGetBudgetsAreSeparateAndBounded() throws Exception {
        var filter = filter(true); var calls = new AtomicInteger();
        for (int i=0;i<31;i++) {
            var response = new MockHttpServletResponse();
            filter.doFilter(request("PUT"), response, (req, res) -> calls.incrementAndGet());
            assertThat(response.getStatus()).isEqualTo(i < 30 ? 200 : 429);
            if (i==30) assertThat(response.getHeader("Retry-After")).isEqualTo("60");
        }
        for (int i=0;i<121;i++) {
            var response = new MockHttpServletResponse();
            filter.doFilter(request("GET"), response, (req, res) -> calls.incrementAndGet());
            assertThat(response.getStatus()).isEqualTo(i < 120 ? 200 : 429);
        }
        assertThat(calls.get()).isEqualTo(150);
    }
    @Test void fourInFlightRequestsBoundAdmissionAndReleaseAfterFailure() throws Exception {
        var filter = filter(true); var entered = new CountDownLatch(4); var release = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Future<?>> tasks = new ArrayList<>();
            for (int i=0;i<4;i++) tasks.add(pool.submit(() -> {
                try { filter.doFilter(request("GET"), new MockHttpServletResponse(), (req, res) -> {
                    entered.countDown();
                    try { assertThat(release.await(10, TimeUnit.SECONDS)).isTrue(); }
                    catch (InterruptedException failure) { throw new AssertionError(failure); }
                }); } catch (Exception failure) { throw new AssertionError(failure); }
            }));
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                var blocked = new MockHttpServletResponse();
                filter.doFilter(request("GET"), blocked, (req, res) -> fail("fifth request entered"));
                assertThat(blocked.getStatus()).isEqualTo(429);
            } finally { release.countDown(); }
            for (var task : tasks) task.get(10, TimeUnit.SECONDS);
        }
        var admitted = new MockHttpServletResponse(); filter.doFilter(request("GET"), admitted, (req, res) -> {});
        assertThat(admitted.getStatus()).isEqualTo(200);
    }
    @Test void anAttemptRefusedByTheOtherInstancesIsGivenBackAndAnOutageRefusesNothing() throws Exception {
        var answer = new java.util.concurrent.atomic.AtomicReference<java.time.Duration>(java.time.Duration.ofSeconds(1));
        SharedLimits shared = (window, budgets) -> {
            if (!budgets.getFirst().name().startsWith("integration:")) return java.time.Duration.ZERO;
            if (answer.get() == null) throw com.lky.kaipay.sharedstate.SharedStateFixtures.outage();
            return answer.get();
        };
        var filter = new IntegrationAuthenticationFilter(new IntegrationProperties(true, false, List.of(binding)),
                (keyId, digest) -> Optional.empty(), new ObjectMapper(), new ClientAddress(""), shared);
        for (int i = 0; i < 40; i++) assertThat(put(filter)).isEqualTo(429);
        answer.set(java.time.Duration.ZERO);
        for (int i = 0; i < 20; i++) assertThat(put(filter)).as("refused attempts used nothing up").isEqualTo(200);
        answer.set(null);
        for (int i = 0; i < 10; i++) assertThat(put(filter)).as("this instance counts alone").isEqualTo(200);
        assertThat(put(filter)).isEqualTo(429);
    }
    private int put(IntegrationAuthenticationFilter filter) throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(request("PUT"), response, (req, res) -> { });
        return response.getStatus();
    }
}
