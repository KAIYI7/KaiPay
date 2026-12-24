package com.lky.kaipay.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.lky.kaipay.merchant.domain.MerchantStatus;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.Attribution;
import com.lky.kaipay.security.SecurityHttpFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** A merchant asks for a return address, an administrator decides, and payers with an open link see the result at once. */
class ReturnUrlIntegrationTest extends AbstractMerchantIntegrationTest {
    private static final String ORIGIN = "http://127.0.0.1:28100";
    private static final String URL = ORIGIN + "/";
    private static final String OTHER = ORIGIN + "/orders/paid";
    private static final String OWN = SETTINGS + "/return-url";
    private static final String ADMIN = "/v1/admin/return-urls";
    private static final Attribution BY = new Attribution("operator", "TEST");
    private static final Map<String, String> REASON = Map.of("reasonCode", "SECURITY_CONCERN");
    private final UUID reference = UUID.randomUUID();
    private HttpHeaders admin;
    private String link;

    @DynamicPropertySource static void switches(DynamicPropertyRegistry registry) {
        registry.add("kaipay.integrations.merchant-managed", () -> true);
        registry.add("kaipay.checkout.page-origin", () -> "http://localhost:28081");
        registry.add("kaipay.checkout.return-origins", () -> ORIGIN);
    }

    @BeforeEach void openALink() {
        admin = security().adminHeaders();
        link = link(shopUser);
    }

    @Test void anApprovedAddressLeadsThePayerBackAndNothingElseDoes() {
        JsonNode empty = own();
        assertThat(empty.fieldNames()).toIterable().containsExactlyInAnyOrder("enabled", "allowedOrigins", "approved", "shown", "open", "refused");
        assertThat(empty.path("enabled").asBoolean()).isTrue();
        assertThat(empty.path("allowedOrigins")).hasSize(1).first().satisfies(origin -> assertThat(origin.asText()).isEqualTo(ORIGIN));
        assertThat(empty.path("approved").isNull() && empty.path("open").isNull() && empty.path("refused").isNull()).isTrue();
        assertThat(empty.path("shown").asBoolean()).isFalse();
        assertThat(back()).isNull();

        var created = post("", Map.of("url", URL));
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        JsonNode requested = data(created);
        assertThat(requested.path("state").asText()).isEqualTo("REQUESTED");
        assertThat(back()).as("not approved yet").isNull();
        JsonNode review = data(browser(HttpMethod.GET, ADMIN + "?state=REQUESTED", null, admin)).path("content").get(0);
        assertThat(review.path("id")).isEqualTo(requested.path("id"));
        assertThat(review.path("url").asText()).isEqualTo(URL);
        assertThat(review.path("merchantId").asText()).isEqualTo(shop.merchantId().toString());
        assertThat(review.path("merchantName").asText()).isEqualTo("Integration key test shop");
        assertThat(review.path("requestedBy").path("username").asText()).startsWith("fixture-");
        assertThat(review.path("requesterInvitedBy").isNull()).isTrue();

        assertThat(data(admin(requested, "approve", null)).path("state").asText()).isEqualTo("APPROVED");
        JsonNode approved = own();
        assertThat(approved.path("approved").path("url").asText()).isEqualTo(URL);
        assertThat(approved.path("shown").asBoolean()).isTrue();
        assertThat(approved.toString()).as("without the administrator").doesNotContain("decidedBy");
        assertThat(back()).isEqualTo(URL + "?reference=" + reference);
        JsonNode paid = payer("POST", "/pay");
        assertThat(paid.path("state").asText()).isEqualTo("PROCESSING");
        assertThat(paid.path("returnUrl").asText()).as("the same before and after Pay").isEqualTo(URL + "?reference=" + reference);

        // Each merchant has its own.
        assertThat(data(browser(HttpMethod.GET, OWN, null, otherUser)).path("approved").isNull()).isTrue();
        String theirs = link(otherUser);
        assertThat(json(machine("GET", "/v1/checkout", theirs, null).body()).path("data").path("returnUrl").isNull()).isTrue();
    }

    @Test void anOpenLinkFollowsEveryChange() {
        approve(URL);
        JsonNode second = data(post("", Map.of("url", OTHER)));
        assertThat(back()).as("the earlier one stays until the decision").startsWith(URL + "?");
        data(admin(second, "reject", REASON));
        assertThat(own().path("refused").path("reasonCode").asText()).isEqualTo("SECURITY_CONCERN");
        assertThat(own().path("open").isNull()).isTrue();
        assertThat(back()).startsWith(URL + "?");

        JsonNode approved = approve(OTHER);
        assertThat(own().path("refused").isNull()).as("the merchant asked again").isTrue();
        assertThat(back()).isEqualTo(OTHER + "?reference=" + reference);
        assertThat(states()).containsExactly("REPLACED", "REJECTED", "APPROVED");
        assertThat(count("merchant_return_urls WHERE state = 'REPLACED' AND ended_by <> requested_by")).isEqualTo(1);

        assertThat(data(end(approved, "remove")).path("state").asText()).isEqualTo("REMOVED");
        assertThat(back()).isNull();
        JsonNode again = approve(OTHER);
        assertThat(back()).isNotNull();
        assertThat(data(admin(again, "revoke", REASON)).path("state").asText()).isEqualTo("REVOKED");
        assertThat(back()).isNull();
        JsonNode last = data(post("", Map.of("url", OTHER)));
        assertThat(data(end(last, "withdraw")).path("state").asText()).isEqualTo("WITHDRAWN");
        assertThat(states()).containsExactly("REPLACED", "REJECTED", "REMOVED", "REVOKED", "WITHDRAWN");
        JsonNode all = data(browser(HttpMethod.GET, ADMIN, null, admin));
        assertThat(all.path("totalElements").asInt()).isEqualTo(5);
        assertThat(all.path("content").get(1).path("endedBy").path("username").isTextual()).isTrue();
    }

    @Test void onlyListedAddressesInTheRightStateAreAccepted() {
        for (String url : List.of("http://localhost:28100/", "http://127.0.0.1:28081/", "http://127.0.0.1:28100", URL + "?a=1", URL + "#a", "javascript:alert(1)", "")) {
            refused(post("", Map.of("url", url)), 400, "RETURN_URL_NOT_ALLOWED");
        }
        refused(post("", Map.of()), 400, "RETURN_URL_NOT_ALLOWED");
        assertThat(count("merchant_return_urls")).isZero();

        JsonNode first = data(post("", Map.of("url", URL)));
        refused(post("", Map.of("url", OTHER)), 409, "RETURN_URL_ALREADY_OPEN");
        refused(admin(first, "revoke", REASON), 409, "RETURN_URL_STATE_CHANGED");
        refused(admin(first, "reject", Map.of()), 400, "INVALID_REVIEW_REASON");
        refused(end(first, "remove"), 409, "RETURN_URL_NOT_APPROVED");
        data(admin(first, "approve", null));
        refused(end(first, "withdraw"), 409, "RETURN_URL_NOT_OPEN");
        refused(admin(first, "approve", null), 409, "RETURN_URL_STATE_CHANGED");
        refused(admin(first, "reject", REASON), 409, "RETURN_URL_STATE_CHANGED");
        refused(admin(first, "revoke", Map.of()), 400, "INVALID_REVIEW_REASON");
        refused(post("", Map.of("url", URL)), 409, "RETURN_URL_ALREADY_APPROVED");
        refused(browser(HttpMethod.POST, ADMIN + "/" + UUID.randomUUID() + "/approve", null, admin), 404, "RETURN_URL_NOT_FOUND");
        refused(browser(HttpMethod.GET, ADMIN + "?page=101", null, admin), 400, "PAGE_OUT_OF_RANGE");
    }

    @Test void anAddressThatTheOperatorTookOffTheListIsNoLongerShownOrApproved() {
        approve(URL);
        jdbc.update("INSERT INTO merchant_return_urls (id, merchant_id, url, state, requested_by, requested_at) SELECT gen_random_uuid(), merchant_id, "
                + "'http://127.0.0.1:28101/', 'REQUESTED', requested_by, now() FROM merchant_return_urls");
        String open = jdbc.queryForObject("SELECT id::text FROM merchant_return_urls WHERE state = 'REQUESTED'", String.class);
        refused(browser(HttpMethod.POST, ADMIN + "/" + open + "/approve", null, admin), 409, "RETURN_URL_NO_LONGER_ALLOWED");
        assertThat(back()).as("a refused approval ends nothing").isNotNull();

        jdbc.update("DELETE FROM merchant_return_urls WHERE state = 'APPROVED'");
        jdbc.update("UPDATE merchant_return_urls SET state = 'APPROVED', decided_by = requested_by, decided_at = now()");
        assertThat(back()).isNull();
        assertThat(own().path("approved").path("url").asText()).isEqualTo("http://127.0.0.1:28101/");
        assertThat(own().path("shown").asBoolean()).isFalse();
        data(end(own().path("approved"), "remove"));
    }

    @Test void aSuspendedMerchantChangesNothingButAnAdministratorCanStillRevoke() {
        JsonNode approved = approve(URL);
        JsonNode open = data(post("", Map.of("url", OTHER)));
        lifecycle.changeStatus(shop.merchantId(), MerchantStatus.ACTIVE, MerchantStatus.SUSPENDED, BY);
        refused(end(open, "withdraw"), 403, "FORBIDDEN");
        refused(end(approved, "remove"), 403, "FORBIDDEN");
        refused(admin(open, "approve", null), 409, "MERCHANT_NOT_ACTIVE");
        JsonNode closed = payer("GET", "");
        assertThat(closed.path("state").asText()).isEqualTo("CLOSED");
        assertThat(closed.path("returnUrl").isTextual()).as("the payer still finds the way back").isTrue();
        data(admin(approved, "revoke", REASON));
        data(admin(open, "reject", REASON));
        assertThat(back()).isNull();
    }

    @Test void onlyTheMerchantsUsersAskAndOnlyAdministratorsDecide() {
        JsonNode open = data(post("", Map.of("url", URL)));
        String id = "/" + open.path("id").asText();
        for (HttpHeaders user : List.of(shopUser, otherUser)) {
            assertThat(browser(HttpMethod.GET, ADMIN, null, user).getStatusCode().value()).isEqualTo(403);
            for (String action : List.of("/approve", "/reject", "/revoke")) {
                assertThat(browser(HttpMethod.POST, ADMIN + id + action, REASON, user).getStatusCode().value()).as(action).isEqualTo(403);
            }
        }
        var browser = new SecurityHttpFixtures.Browser();
        security().refresh(browser);
        HttpHeaders anonymous = browser.headers();
        String shopId = shop.merchantId().toString();
        for (HttpHeaders user : List.of(otherUser, admin, anonymous)) {
            int expected = user == anonymous ? 401 : 403;
            assertThat(browser(HttpMethod.GET, OWN, null, user, "X-Merchant-Id", shopId).getStatusCode().value()).isEqualTo(expected);
            for (String action : List.of("", id + "/withdraw", id + "/remove")) {
                assertThat(browser(HttpMethod.POST, OWN + action, Map.of("url", OTHER), user, "X-Merchant-Id", shopId).getStatusCode().value())
                        .as(action).isEqualTo(expected);
            }
        }
        for (HttpHeaders user : List.of(shopUser, admin)) {
            HttpHeaders withoutToken = new HttpHeaders();
            withoutToken.putAll(user);
            withoutToken.remove("X-CSRF-TOKEN");
            assertThat(browser(HttpMethod.POST, user == admin ? ADMIN + id + "/approve" : OWN + id + "/withdraw", null, withoutToken).getStatusCode().value()).isEqualTo(403);
        }
        // Another merchant's address, named under one's own merchant.
        refused(browser(HttpMethod.POST, OWN + id + "/withdraw", null, otherUser), 409, "RETURN_URL_NOT_OPEN");
        assertThat(states()).containsExactly("REQUESTED");
    }

    @Test void aPageThatIsOutOfDateEndsNothingElse() {
        JsonNode first = approve(URL);
        JsonNode second = data(post("", Map.of("url", OTHER)));
        data(admin(second, "approve", null));
        refused(end(first, "remove"), 409, "RETURN_URL_NOT_APPROVED");
        JsonNode third = data(post("", Map.of("url", URL)));
        data(end(third, "withdraw"));
        JsonNode fourth = data(post("", Map.of("url", URL)));
        refused(end(third, "withdraw"), 409, "RETURN_URL_NOT_OPEN");
        assertThat(own().path("open").path("id")).isEqualTo(fourth.path("id"));
        assertThat(back()).startsWith(OTHER + "?");
    }

    @Test void aRevocationIsShownBesideAnOlderRequestUntilItIsOutdated() {
        JsonNode first = approve(URL);
        JsonNode second = data(post("", Map.of("url", OTHER)));
        data(admin(first, "revoke", REASON));
        JsonNode both = own();
        assertThat(both.path("approved").isNull()).isTrue();
        assertThat(both.path("open").path("id")).isEqualTo(second.path("id"));
        assertThat(both.path("refused").path("id")).isEqualTo(first.path("id"));
        assertThat(both.path("refused").path("reasonCode").asText()).isEqualTo("SECURITY_CONCERN");
        data(end(second, "withdraw"));
        assertThat(own().path("refused").path("id")).as("withdrawing the older request answers nothing").isEqualTo(first.path("id"));

        JsonNode third = data(post("", Map.of("url", OTHER)));
        assertThat(own().path("refused").isNull()).as("asked again").isTrue();
        data(admin(third, "approve", null));
        JsonNode fourth = data(post("", Map.of("url", URL)));
        data(admin(third, "revoke", REASON));
        data(admin(fourth, "approve", null));
        assertThat(own().path("refused").isNull()).as("another address was approved since").isTrue();
        JsonNode fifth = data(post("", Map.of("url", OTHER)));
        data(admin(fourth, "revoke", REASON));
        data(admin(fifth, "reject", Map.of("reasonCode", "WRONG_ADDRESS")));
        assertThat(own().path("refused").path("id")).as("only the newer of two").isEqualTo(fifth.path("id"));
    }

    @Test void onlyOneOfTwoSimultaneousRequestsOrDecisionsWins() throws Exception {
        assertThat(together(() -> post("", Map.of("url", URL)), () -> post("", Map.of("url", OTHER)))).containsExactlyInAnyOrder(201, 409);
        JsonNode open = own().path("open");
        assertThat(together(() -> admin(open, "approve", null), () -> admin(open, "approve", null))).containsExactlyInAnyOrder(200, 409);
        JsonNode next = data(post("", Map.of("url", open.path("url").asText().equals(URL) ? OTHER : URL)));
        assertThat(together(() -> admin(next, "approve", null), () -> end(next, "withdraw"))).containsExactlyInAnyOrder(200, 409);
        assertThat(count("merchant_return_urls WHERE state = 'APPROVED'")).isEqualTo(1);
        assertThat(count("merchant_return_urls WHERE state = 'REQUESTED'")).isZero();
        assertThat(back()).isNotNull();
    }

    private JsonNode approve(String url) { return data(admin(data(post("", Map.of("url", url))), "approve", null)); }
    private JsonNode own() { return data(browser(HttpMethod.GET, OWN, null, shopUser)); }
    private ResponseEntity<String> post(String action, Object body) { return browser(HttpMethod.POST, OWN + action, body, shopUser); }
    private ResponseEntity<String> end(JsonNode address, String action) { return post("/" + address.path("id").asText() + "/" + action, null); }
    private ResponseEntity<String> admin(JsonNode address, String action, Object body) {
        return browser(HttpMethod.POST, ADMIN + "/" + address.path("id").asText() + "/" + action, body, admin);
    }
    private List<String> states() { return jdbc.queryForList("SELECT state FROM merchant_return_urls ORDER BY number", String.class); }

    private String link(HttpHeaders user) {
        var opened = machine("PUT", "/v1/integrations/checkouts/" + reference, createKey(user).path("credential").asText(), "{\"amountCents\":4800,\"currency\":\"MYR\"}");
        assertThat(opened.statusCode()).as(opened.body()).isEqualTo(200);
        return json(opened.body()).path("data").path("checkoutUrl").asText().split("#")[1];
    }

    private JsonNode payer(String method, String path) {
        var answer = machine(method, "/v1/checkout" + path, link, null);
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
        return json(answer.body()).path("data");
    }

    /** Where the payer's page leads now, or null. */
    private String back() { return payer("GET", "").path("returnUrl").textValue(); }

    private void refused(ResponseEntity<String> answer, int status, String code) {
        assertThat(answer.getStatusCode().value()).as(answer.getBody()).isEqualTo(status);
        assertThat(json(answer.getBody()).path("code").asText()).isEqualTo(code);
    }

    /** Both requests wait behind the merchant's lock before either can go on. */
    private List<Integer> together(Supplier<ResponseEntity<String>> one, Supplier<ResponseEntity<String>> two) throws Exception {
        try (var threads = Executors.newFixedThreadPool(2);
             var holder = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            holder.setAutoCommit(false);
            List<java.util.concurrent.Future<ResponseEntity<String>>> running;
            try (var statement = holder.createStatement()) {
                statement.execute("SELECT 1 FROM merchants WHERE id = '" + shop.merchantId() + "' FOR NO KEY UPDATE");
                running = List.of(threads.submit(one::get), threads.submit(two::get));
                await().atMost(Duration.ofSeconds(10)).until(() -> count("pg_stat_activity WHERE datname = current_database() "
                        + "AND cardinality(pg_blocking_pids(pid)) > 0") >= 2);
            } finally { holder.rollback(); }
            return List.of(running.get(0).get(20, TimeUnit.SECONDS).getStatusCode().value(), running.get(1).get(20, TimeUnit.SECONDS).getStatusCode().value());
        }
    }
}
