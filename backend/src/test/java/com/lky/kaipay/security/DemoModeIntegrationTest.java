package com.lky.kaipay.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.AbstractPostgresIntegrationTest;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.header.HeaderWriterFilter;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.filter.CorsFilter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/** The public demo over HTTP, on real PostgreSQL. The test client is the trusted proxy, so it can speak for many visitors. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "kaipay.demo.enabled=true", "kaipay.demo.actions=4", "kaipay.security.trusted-proxy=127.0.0.1"})
@DirtiesContext
class DemoModeIntegrationTest extends AbstractPostgresIntegrationTest {
    private static final AtomicInteger NEXT = new AtomicInteger();
    @Autowired private TestRestTemplate http;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper mapper;
    @Autowired private DemoSandboxes sandboxes;
    @Autowired private Sessions sessions;
    @Autowired private List<SecurityFilterChain> chains;
    @MockitoSpyBean private DemoIdentityStore identities;
    private final Set<UUID> started = new HashSet<>();

    /** A browser at its own address. */
    private final class Visitor {
        private final SecurityHttpFixtures.Browser browser = new SecurityHttpFixtures.Browser();
        private final String address;
        private String merchant, customer;
        private UUID user;

        private Visitor(String address) { this.address = address; }

        private ResponseEntity<String> send(HttpMethod method, String path, Object body, Map<String, String> more) {
            HttpHeaders headers = browser.headers();
            headers.set(ClientAddress.HEADER, address);
            if (body != null) headers.setContentType(MediaType.APPLICATION_JSON);
            if (merchant != null) headers.set("X-Merchant-Id", merchant);
            more.forEach(headers::set);
            // As text, so that the request says how long it is, as a browser's does.
            Object content = body == null || body instanceof MultiValueMap || more.containsKey("X-Unknown-Length") ? body
                    : mapper.valueToTree(body).toString();
            var response = http.exchange(path, method, new HttpEntity<>(content, headers), String.class);
            browser.acceptCookies(response);
            return response;
        }
        private ResponseEntity<String> get(String path) { return send(HttpMethod.GET, path, null, Map.of()); }
        private ResponseEntity<String> post(String path, Object body) {
            return send(HttpMethod.POST, path, body, Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        }
        private void refresh() { security().refresh(browser); }
        private ResponseEntity<String> start() {
            refresh();
            var response = post(DemoModeFilter.START, null);
            if (response.getStatusCode().value() == 204) {
                refresh();
                JsonNode me = data(get("/v1/auth/me"));
                user = UUID.fromString(me.path("id").asText());
                started.add(user);
                merchant = me.path("merchants").get(0).path("id").asText();
                customer = me.path("merchants").get(0).path("customer").path("id").asText();
            }
            return response;
        }
        private ResponseEntity<String> pay() {
            return post("/v1/payments", Map.of("amountCents", 5000, "currency", "MYR", "customerId", customer));
        }
    }

    private Visitor visitor() {
        int number = NEXT.incrementAndGet();
        return new Visitor("198.51." + number / 250 + "." + (number % 250 + 1));
    }
    private Visitor inSandbox() {
        Visitor visitor = visitor();
        assertThat(visitor.start().getStatusCode().value()).isEqualTo(204);
        return visitor;
    }
    private JsonNode body(ResponseEntity<String> response) {
        try { return mapper.readTree(response.getBody()); }
        catch (Exception unreadable) { throw new AssertionError(response.toString(), unreadable); }
    }
    private JsonNode data(ResponseEntity<String> response) {
        assertThat(response.getStatusCode().is2xxSuccessful()).as(response.toString()).isTrue();
        return body(response).path("data");
    }
    private void refused(ResponseEntity<String> response, int status, String code) {
        assertThat(response.getStatusCode().value()).as(response.toString()).isEqualTo(status);
        assertThat(body(response).path("code").asText()).isEqualTo(code);
    }
    private long rows() {
        long rows = 0;
        for (String table : new String[]{"merchants", "customers", "merchant_status_events", "demo_users", "demo_merchant_memberships"}) {
            rows += jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
        }
        return rows;
    }

    @BeforeEach void showEveryAnswer() {
        // The optional Apache client would follow Retry-After and try again, and keep cookies.
        http.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
    }
    @AfterEach void cleanup() {
        started.forEach(sandboxes::end);
        String mine = "(SELECT id FROM merchants WHERE name LIKE 'Demo shop %')";
        jdbc.update("DELETE FROM payment_events_outbox WHERE aggregate_id IN (SELECT id::text FROM payments WHERE merchant_id IN " + mine + ")");
        jdbc.update("DELETE FROM payment_events_outbox WHERE aggregate_id IN (SELECT id::text FROM refunds WHERE merchant_id IN " + mine + ")");
        jdbc.update("DELETE FROM ledger_entries WHERE journal_id IN (SELECT id FROM journals WHERE merchant_id IN " + mine + ")");
        for (String table : List.of("journals", "accounts", "refunds", "idempotency_records", "payments", "customers",
                "merchant_status_events", "demo_merchant_memberships")) {
            jdbc.update("DELETE FROM " + table + " WHERE merchant_id IN " + mine);
        }
        jdbc.update("DELETE FROM merchants WHERE name LIKE 'Demo shop %'");
    }

    @Test void oneButtonGivesAVisitorAShopThatCanTakeAPayment() {
        Visitor visitor = visitor();
        visitor.refresh();
        String before = visitor.browser.cookie;
        String token = visitor.browser.token;

        var response = visitor.post(DemoModeFilter.START, null);
        assertThat(response.getStatusCode().value()).isEqualTo(204);
        assertThat(visitor.browser.cookie).isNotEqualTo(before);
        assertThat(response.getHeaders().getFirst(HttpHeaders.SET_COOKIE)).contains("HttpOnly", "SameSite=Strict");
        // The token of the earlier session is worth nothing now.
        refused(visitor.post("/v1/payments", Map.of()), 403, "FORBIDDEN");
        visitor.refresh();
        assertThat(visitor.browser.token).isNotEqualTo(token);

        JsonNode me = data(visitor.get("/v1/auth/me"));
        started.add(UUID.fromString(me.path("id").asText()));
        assertThat(me.path("roles")).hasSize(1).allSatisfy(role -> assertThat(role.asText()).isEqualTo("MERCHANT"));
        assertThat(me.path("merchants")).hasSize(1);
        JsonNode shop = me.path("merchants").get(0);
        assertThat(shop.path("name").asText()).matches("Demo shop \\d{4}");
        visitor.merchant = shop.path("id").asText();
        visitor.customer = shop.path("customer").path("id").asText();
        String payment = data(visitor.pay()).path("id").asText();
        assertThat(data(visitor.get("/v1/payments")).path("totalElements").asInt()).isEqualTo(1);
        // The bank's answer comes through Kafka, which this test doesn't run.
        jdbc.update("UPDATE payments SET status = 'AUTHORIZED' WHERE id = ?::uuid", payment);
        assertThat(data(visitor.post("/v1/payments/" + payment + "/capture", null)).path("status").asText()).isEqualTo("CAPTURED");
        assertThat(visitor.post("/v1/payments/" + payment + "/refunds", Map.of("amountCents", 5000)).getStatusCode().value()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT password_hash FROM demo_users WHERE id = ?::uuid", String.class, me.path("id").asText()))
                .isEqualTo(DemoController.NO_PASSWORD);

        var old = new HttpHeaders(); old.set(HttpHeaders.COOKIE, before);
        assertThat(http.exchange("/v1/auth/me", HttpMethod.GET, new HttpEntity<>(old), String.class).getStatusCode().value()).isEqualTo(401);
    }

    @Test void visitorsNeverSeeEachOther() {
        Visitor first = inSandbox(), second = inSandbox();
        String payment = data(first.pay()).path("id").asText();
        assertThat(first.get("/v1/payments/" + payment).getStatusCode().value()).isEqualTo(200);

        refused(second.get("/v1/payments/" + payment), 404, "PAYMENT_NOT_FOUND");
        refused(second.post("/v1/payments/" + payment + "/capture", null), 404, "PAYMENT_NOT_FOUND");
        assertThat(data(second.get("/v1/payments")).path("totalElements").asInt()).isZero();
        String own = second.merchant;
        second.merchant = first.merchant;
        for (String path : new String[]{"/v1/payments", "/v1/payments/" + payment, "/v1/payments/" + payment + "/refunds",
                "/v1/ledger/balance", "/v1/ledger/journals"}) {
            refused(second.get(path), 403, "FORBIDDEN");
        }
        refused(second.post("/v1/payments", Map.of("amountCents", 100, "currency", "MYR", "customerId", first.customer)), 403, "FORBIDDEN");
        second.merchant = own;
        refused(second.post("/v1/payments", Map.of("amountCents", 100, "currency", "MYR", "customerId", first.customer)), 404, "CUSTOMER_NOT_FOUND");
    }

    @Test void theButtonNeedsACsrfToken() {
        long before = rows();
        Visitor visitor = visitor();
        assertThat(visitor.post(DemoModeFilter.START, null).getStatusCode().value()).isEqualTo(401);
        visitor.refresh();
        visitor.browser.token = "wrong";
        assertThat(visitor.post(DemoModeFilter.START, null).getStatusCode().value()).isEqualTo(401);
        assertThat(rows()).isEqualTo(before);
    }

    @Test void startingOverLeavesTheOldSandboxForGood() {
        Visitor visitor = inSandbox();
        String oldCookie = visitor.browser.cookie, oldShop = visitor.merchant;
        UUID oldUser = visitor.user;
        int active = sandboxes.active();
        visitor.pay();

        assertThat(visitor.start().getStatusCode().value()).isEqualTo(204);
        assertThat(visitor.merchant).isNotEqualTo(oldShop);
        assertThat(visitor.user).isNotEqualTo(oldUser);
        assertThat(sandboxes.active()).isEqualTo(active);
        assertThat(data(visitor.get("/v1/payments")).path("totalElements").asInt()).isZero();
        visitor.merchant = oldShop;
        refused(visitor.get("/v1/payments"), 403, "FORBIDDEN");
        visitor.browser.cookie = oldCookie;
        refused(visitor.get("/v1/payments"), 401, "UNAUTHORIZED");
    }

    @Test void oneNetworkGetsThreeSandboxesAndLeavingOneFreesItsPlace() {
        // Different addresses of one IPv6 network, as one person can have them.
        Visitor[] same = new Visitor[4];
        for (int i = 0; i < 4; i++) same[i] = new Visitor("2001:db8:1:1::" + (i + 1));
        for (int i = 0; i < 3; i++) assertThat(same[i].start().getStatusCode().value()).isEqualTo(204);

        long before = rows();
        var refusal = same[3].start();
        refused(refusal, 429, "DEMO_VISITOR_LIMIT");
        assertThat(Long.parseLong(refusal.getHeaders().getFirst(HttpHeaders.RETRY_AFTER))).isBetween(1L, 1200L);
        assertThat(rows()).isEqualTo(before);
        assertThat(new Visitor("2001:db8:1:2::1").start().getStatusCode().value()).isEqualTo(204);

        assertThat(same[0].post("/v1/auth/logout", null).getStatusCode().value()).isEqualTo(204);
        assertThat(same[3].start().getStatusCode().value()).isEqualTo(204);
        // The fifth start is the last one in this hour. Being refused after it doesn't cost the sandbox.
        assertThat(same[3].start().getStatusCode().value()).isEqualTo(204);
        refused(same[3].start(), 429, "DEMO_VISITOR_LIMIT");
        same[3].refresh();
        assertThat(same[3].pay().getStatusCode().value()).isEqualTo(201);
    }

    @Test void aProxyThatDoesNotNameTheVisitorGetsNoSandbox() {
        Visitor unnamed = new Visitor("unknown");
        refused(unnamed.start(), 429, "DEMO_VISITOR_LIMIT");
    }

    @Test void aFailedStartLeavesNothingBehind() {
        long before = rows();
        int active = sandboxes.active();
        Visitor visitor = visitor();
        doThrow(new IllegalStateException("fixture failure")).when(identities).addMembership(any(), any());
        for (int i = 0; i < 6; i++) refused(visitor.start(), 500, "INTERNAL_ERROR");
        assertThat(rows()).isEqualTo(before);
        assertThat(sandboxes.active()).isEqualTo(active);
        refused(visitor.get("/v1/auth/me"), 401, "UNAUTHORIZED");

        org.mockito.Mockito.reset(identities);
        assertThat(visitor.start().getStatusCode().value()).isEqualTo(204);
    }

    @Test void aFailedSignInAfterTheShopIsStoredGivesThePlaceBack() {
        long before = rows();
        int active = sandboxes.active();
        Visitor visitor = visitor();
        // Its withoutPassword() returns null, which only the sign-in notices.
        doReturn(Optional.of(mock(DemoPrincipal.class))).when(identities).findById(any());
        for (int i = 0; i < 6; i++) refused(visitor.start(), 500, "INTERNAL_ERROR");
        assertThat(rows()).isGreaterThan(before);
        assertThat(sandboxes.active()).isEqualTo(active);
        refused(visitor.get("/v1/auth/me"), 401, "UNAUTHORIZED");

        org.mockito.Mockito.reset(identities);
        assertThat(visitor.start().getStatusCode().value()).isEqualTo(204);
    }

    @Test void aSandboxAllowsALimitedNumberOfActions() {
        Visitor visitor = inSandbox();
        for (int i = 0; i < 4; i++) assertThat(visitor.pay().getStatusCode().value()).isEqualTo(201);
        refused(visitor.pay(), 422, "DEMO_ACTIONS_USED_UP");
        assertThat(data(visitor.get("/v1/payments")).path("totalElements").asInt()).isEqualTo(4);
        visitor.start();
        assertThat(visitor.pay().getStatusCode().value()).isEqualTo(201);
    }

    @Test void largeRequestsAreRefusedBeforeTheyAreRead() {
        Visitor visitor = inSandbox();
        refused(visitor.post("/v1/payments", Map.of("amountCents", 100, "currency", "MYR", "customerId", visitor.customer,
                "metadata", Map.of("note", "x".repeat(DemoModeFilter.MAX_BODY_BYTES)))), 400, "VALIDATION_FAILED");
        refused(visitor.send(HttpMethod.POST, "/v1/payments", Map.of("amountCents", 100), Map.of("X-Unknown-Length", "")), 400, "VALIDATION_FAILED");
        assertThat(data(visitor.get("/v1/payments")).path("totalElements").asInt()).isZero();
    }

    @Test void anEndedSandboxEndsItsSession() {
        Visitor visitor = inSandbox();
        sandboxes.end(visitor.user);
        refused(visitor.get("/v1/payments"), 401, "UNAUTHORIZED");
        String cookie = visitor.browser.cookie;
        visitor.refresh();
        assertThat(visitor.browser.cookie).isNotEqualTo(cookie);
        assertThat(visitor.start().getStatusCode().value()).isEqualTo(204);

        // Also if the first request after the end is the start itself, still with the token of the ended session
        sandboxes.end(visitor.user);
        assertThat(visitor.post(DemoModeFilter.START, null).getStatusCode().value()).isEqualTo(204);
        visitor.refresh();
        started.add(UUID.fromString(data(visitor.get("/v1/auth/me")).path("id").asText()));
    }

    @Test void theFiltersStandInTheRightPlaces() {
        var browser = chains.stream().map(SecurityFilterChain::getFilters)
                .filter(filters -> filters.stream().anyMatch(DemoModeFilter.class::isInstance)).toList();
        assertThat(browser).hasSize(1);
        assertThat(browser.getFirst().stream().<Class<?>>map(Object::getClass).toList()).containsSubsequence(
                HeaderWriterFilter.class, CorsFilter.class, DemoModeFilter.class, SessionIdentityFilter.class,
                InvitationFormFilter.class, CsrfFilter.class, DemoSandboxFilter.class, AuthorizationFilter.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PUT /v1/payments application/x-www-form-urlencoded 5000 403", "DELETE /anything application/x-www-form-urlencoded 5000 403",
            "POST /v1/auth/login application/x-www-form-urlencoded 5000 403", "POST /v1/demo/start multipart/form-data;boundary=b 5000000 400"})
    void aRefusalDoesNotWaitForTheBody(String request) throws Exception {
        String[] parts = request.split(" ");
        // Announces a body that Tomcat would accept, and never sends it. If anything waited for it, there would be no answer.
        assertThat(raw(parts[0], parts[1], parts[2], Long.parseLong(parts[3]), "")).startsWith("HTTP/1.1 " + parts[4]);
    }

    @Test void aBrokenRequestLeavesNoLongSessionBehind() throws Exception {
        for (String[] broken : new String[][]{{DemoModeFilter.START + "?x=%zz", "text/plain", "x=1"},
                {DemoModeFilter.START, "application/x-www-form-urlencoded", "%zz"}}) {
            var before = Set.copyOf(sessions.byId.keySet());
            assertThat(raw("POST", broken[0], broken[1], 3, broken[2])).startsWith("HTTP/1.1 4");
            var left = new HashMap<>(sessions.byId);
            left.keySet().removeAll(before);
            assertThat(left.values()).isNotEmpty().allSatisfy(session ->
                    assertThat(session.getMaxInactiveInterval()).isEqualTo(DemoModeFilter.ANONYMOUS_SESSION_SECONDS));
        }
    }
    private String raw(String method, String path, String type, long length, String body) throws Exception {
        var server = java.net.URI.create(http.getRootUri());
        try (var socket = new java.net.Socket(server.getHost(), server.getPort())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write((method + " " + path + " HTTP/1.1\r\nHost: " + server.getAuthority() + "\r\nContent-Type: " + type
                    + "\r\nContent-Length: " + length + "\r\nConnection: close\r\n\r\n" + body).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            return new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(), java.nio.charset.StandardCharsets.US_ASCII)).readLine();
        }
    }

    @Test void nobodySignsInWithAPasswordEvenWithAnExistingAccount() {
        for (String role : new String[]{"ADMIN", "MERCHANT"}) {
            var account = security().provision(role, true);
            Visitor visitor = visitor();
            visitor.refresh();
            var form = new LinkedMultiValueMap<String, String>();
            form.add("username", account.username()); form.add("password", account.password());
            var response = visitor.send(HttpMethod.POST, "/v1/auth/login", form, Map.of("Content-Type", "application/x-www-form-urlencoded"));
            refused(response, 403, "FORBIDDEN");
            refused(visitor.get("/v1/auth/me"), 401, "UNAUTHORIZED");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET /v1/events/outbox", "GET /v1/events/dlt", "GET /v1/events/unfinished", "GET /v1/admin/invitations", "POST /v1/admin/invitations",
            "GET /v1/admin/payouts", "GET /v1/admin/callbacks", "GET /v1/merchant-integration", "POST /v1/merchant-integration/keys",
            "GET /v1/onboarding/applications", "POST /v1/onboarding/applications", "GET /v1/payouts", "GET /v1/webhooks/deliveries",
            "GET /v1/reconciliation/runs", "GET /v1/merchants/balance", "GET /v1/anything", "PUT /v1/payments", "DELETE /v1/payments",
            "GET /v1/demo/start", "GET /", "GET /error"})
    void everythingElseIsClosedForVisitorsAndForStrangers(String route) {
        String[] parts = route.split(" ");
        Visitor visitor = inSandbox(), stranger = visitor();
        stranger.refresh();
        for (Visitor caller : new Visitor[]{visitor, stranger}) {
            refused(caller.send(HttpMethod.valueOf(parts[0]), parts[1], null, Map.of()), 403, "FORBIDDEN");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"HEAD /v1/payments", "OPTIONS /v1/payments", "GET /v1/payments;x=1", "GET /v1//payments",
            "GET /v1/%61dmin/invitations", "GET /v1/payments/..%2fadmin%2finvitations", "GET /v1/payments/../admin/invitations",
            "GET /v1/payments/%2e%2e/admin/invitations", "POST /v1/auth/login/", "POST /v1/auth/%6cogin", "POST /V1/auth/login"})
    void unusualSpellingsOpenNothing(String route) throws Exception {
        String[] parts = route.split(" ");
        Visitor visitor = inSandbox();
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(http.getRootUri() + parts[1]))
                .method(parts[0], java.net.http.HttpRequest.BodyPublishers.noBody())
                .header("Cookie", visitor.browser.cookie).header("X-CSRF-TOKEN", visitor.browser.token)
                .header("X-Merchant-Id", visitor.merchant).build();
        try (var client = java.net.http.HttpClient.newHttpClient()) {
            assertThat(client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode()).isIn(400, 403);
        }
    }

    @Test void aLargeFormIsRefusedBeforeAnythingReadsIt() {
        // The size is checked first, before anything looks for a CSRF token in the parameters.
        Visitor stranger = visitor();
        for (String path : new String[]{DemoModeFilter.START, "/v1/auth/logout", "/v1/payments"}) {
            var form = new LinkedMultiValueMap<String, Object>();
            form.add("part", "x".repeat(DemoModeFilter.MAX_BODY_BYTES));
            refused(stranger.send(HttpMethod.POST, path, form, Map.of("Content-Type", "multipart/form-data")), 400, "VALIDATION_FAILED");
            refused(stranger.send(HttpMethod.POST, "/v1/anything", form, Map.of("Content-Type", "multipart/form-data")), 403, "FORBIDDEN");
        }
    }

    @Test void aDoubleClickStartsOneSandbox() throws Exception {
        Visitor visitor = visitor();
        visitor.refresh();
        int active = sandboxes.active();
        String cookie = visitor.browser.cookie;
        List<Future<Integer>> clicks = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(4)) {
            var gate = new CountDownLatch(1);
            for (int i = 0; i < 4; i++) {
                Visitor click = new Visitor(visitor.address);
                click.browser.cookie = cookie; click.browser.token = visitor.browser.token;
                clicks.add(pool.submit(() -> { gate.await(); return click.post(DemoModeFilter.START, null).getStatusCode().value(); }));
            }
            gate.countDown();
            List<Integer> answers = new ArrayList<>();
            for (var click : clicks) answers.add(click.get());
            // A click that comes after the first one is done finds no session any more.
            assertThat(answers).containsOnlyOnce(204).allMatch(status -> List.of(204, 401, 403).contains(status));
        }
        assertThat(sandboxes.active()).isEqualTo(active + 1);
        jdbc.queryForList("SELECT id FROM demo_users WHERE password_hash = ?", UUID.class, DemoController.NO_PASSWORD).forEach(started::add);
    }

    @Test void theSessionHoldsNoPasswordAndOneWithoutAVisitorEndsSoon() {
        Visitor visitor = visitor();
        visitor.refresh();
        assertThat(session(visitor).getMaxInactiveInterval()).isEqualTo(DemoModeFilter.ANONYMOUS_SESSION_SECONDS);
        visitor.start();
        assertThat(session(visitor).getMaxInactiveInterval()).isEqualTo(1200);
        var context = (SecurityContext) session(visitor).getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        assertThat(context.getAuthentication().getCredentials()).isNull();
        assertThat(context.getAuthentication().getPrincipal()).isInstanceOfSatisfying(DemoPrincipal.class, principal -> {
            assertThat(principal.id()).isEqualTo(visitor.user);
            assertThat(principal.password()).isNull();
        });
    }
    private HttpSession session(Visitor visitor) { return sessions.byId.get(visitor.browser.cookie.substring("JSESSIONID=".length())); }

    /** The server's own view of the sessions. */
    @TestConfiguration(proxyBeanMethods = false)
    static class Sessions implements HttpSessionListener {
        private final Map<String, HttpSession> byId = new ConcurrentHashMap<>();
        @Override public void sessionCreated(HttpSessionEvent event) { byId.put(event.getSession().getId(), event.getSession()); }
    }

    @Test void anInvitationFormIsRefusedToo() {
        Visitor visitor = inSandbox();
        var form = new LinkedMultiValueMap<String, String>();
        form.add("username", "somebody"); form.add("code", "0".repeat(32)); form.add("password", "a-long-enough-password");
        refused(visitor.send(HttpMethod.POST, InvitationFormFilter.PATH, form, Map.of("Content-Type", "application/x-www-form-urlencoded")), 403, "FORBIDDEN");
    }
}
