package com.lky.kaipay.payout.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.payout.AbstractPayoutIntegrationTest;
import com.lky.kaipay.payout.service.PayoutService.CreateOutcome;
import com.lky.kaipay.security.SecurityHttpFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Real HTTP sessions and PostgreSQL rows: payouts come from the payout service, and the routes only read them. */
class PayoutVisibilityIntegrationTest extends AbstractPayoutIntegrationTest {

    private static final String BASE = "/v1/payouts";
    private static final String ADMIN = "/v1/admin/payouts";
    private static final Instant CYCLE_1 = T0.plusSeconds(100);
    private static final Instant CYCLE_2 = T0.plusSeconds(300);

    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper mapper;

    private Merchant a;
    private Merchant b;
    private UUID capture;
    private UUID refund;
    private UUID payoutA;
    private UUID payoutB;
    private SecurityHttpFixtures.Account merchantUser;
    private SecurityHttpFixtures.Account adminUser;

    @BeforeEach
    void fixtures() {
        a = merchant("Payout view A");
        b = merchant("Payout view B");
        capture = capture(a, 10_000, T0.plusSeconds(10));
        refund = refund(a, capture, 3_000, T0.plusSeconds(20));
        capture(b, 5_000, T0.plusSeconds(10));
        List<CreateOutcome> created = payoutService.createPayouts(CYCLE_1);
        payoutA = payoutOf(created, a);
        payoutB = payoutOf(created, b);
        merchantUser = security().provision("MERCHANT", true, a.getId());
        adminUser = security().provision("ADMIN", true);
    }

    @Test
    void authenticationRolesAndNoMutationRoutes() {
        HttpHeaders forged = new HttpHeaders();
        forged.set("X-Merchant-Id", a.getId().toString());
        String adminScope = "?merchantId=" + a.getId();
        List<String> merchantPaths = List.of(BASE, BASE + "/" + payoutA, BASE + "/" + payoutA + "/items");
        List<String> adminPaths = List.of(ADMIN + adminScope, ADMIN + "/" + payoutA + adminScope,
                ADMIN + "/" + payoutA + "/items" + adminScope);
        HttpHeaders merchant = merchantHeaders();
        HttpHeaders noScope = new HttpHeaders();
        noScope.putAll(merchant);
        noScope.remove("X-Merchant-Id");
        HttpHeaders admin = adminHeaders();
        admin.set("X-Merchant-Id", a.getId().toString());
        for (String path : merchantPaths) {
            assertThat(status(path, forged)).as(path).isEqualTo(401);
            assertThat(status(path, noScope)).as(path).isEqualTo(403);
            assertThat(status(path, admin)).as(path).isEqualTo(403);
            assertThat(status(path, merchant)).as(path).isEqualTo(200);
        }
        for (String path : adminPaths) {
            assertThat(status(path, forged)).as(path).isEqualTo(401);
            assertThat(status(path, merchant)).as(path).isEqualTo(403);
            assertThat(status(path, admin)).as(path).isEqualTo(200);
        }

        // Both sessions carry a valid CSRF token, so a refusal here means that no such route is open.
        for (HttpMethod method : List.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE)) {
            for (String path : List.of(BASE, BASE + "/" + payoutA, BASE + "/" + payoutA + "/settle")) {
                assertThat(exchange(path, method, merchant).getStatusCode().value()).as(method + " " + path).isEqualTo(403);
            }
            for (String path : List.of(ADMIN, ADMIN + "/" + payoutA, ADMIN + "/" + payoutA + "/settle")) {
                assertThat(exchange(path, method, admin).getStatusCode().value()).as(method + " " + path).isEqualTo(403);
            }
        }
        assertThat(payoutCount()).isEqualTo(2);
        assertThat(payout(payoutA)).containsEntry("status", "PENDING");
    }

    @Test
    void merchantSeesOnlyItsOwnPayoutsWithItemsThatAddUp() throws Exception {
        HttpHeaders headers = merchantHeaders();
        long expected = captureNet(10_000) - refundNet(3_000);

        JsonNode list = data(get(BASE, headers));
        assertThat(list.path("totalElements").asInt()).isEqualTo(1);
        JsonNode summary = list.path("content").get(0);
        assertThat(summary.path("payoutId").asText()).isEqualTo(payoutA.toString());
        assertThat(summary.path("merchantId").asText()).isEqualTo(a.getId().toString());
        assertThat(summary.path("status").asText()).isEqualTo("PENDING");
        assertThat(summary.path("amountCents").asLong()).isEqualTo(expected);
        assertThat(summary.path("currency").asText()).isEqualTo("MYR");
        assertThat(summary.path("itemCount").asInt()).isEqualTo(2);
        assertThat(Instant.parse(summary.path("cutoffExclusive").asText())).isEqualTo(CYCLE_1);
        assertThat(summary.path("completedAt").isNull()).isTrue();
        assertThat(data(get(BASE + "/" + payoutA, headers))).isEqualTo(summary);

        JsonNode items = data(get(BASE + "/" + payoutA + "/items", headers));
        assertThat(items.path("totalElements").asInt()).isEqualTo(2);
        JsonNode captured = items.path("content").get(0);
        assertThat(captured.path("sourceType").asText()).isEqualTo("PAYMENT_CAPTURE");
        assertThat(captured.path("paymentId").asText()).isEqualTo(capture.toString());
        assertThat(captured.path("refundId").isNull()).isTrue();
        assertThat(captured.path("amountCents").asLong()).isEqualTo(captureNet(10_000));
        JsonNode refunded = items.path("content").get(1);
        assertThat(refunded.path("sourceType").asText()).isEqualTo("PAYMENT_REFUND");
        assertThat(refunded.path("paymentId").asText()).isEqualTo(capture.toString());
        assertThat(refunded.path("refundId").asText()).isEqualTo(refund.toString());
        assertThat(refunded.path("amountCents").asLong()).isEqualTo(-refundNet(3_000));
        assertThat(captured.path("amountCents").asLong() + refunded.path("amountCents").asLong()).isEqualTo(expected);

        // A foreign payout and a missing one look the same, for the payout and for its items.
        for (String suffix : List.of("", "/items")) {
            var foreign = get(BASE + "/" + payoutB + suffix, headers);
            var missing = get(BASE + "/" + UUID.randomUUID() + suffix, headers);
            assertThat(foreign.getStatusCode().value()).isEqualTo(404);
            assertThat(missing.getStatusCode().value()).isEqualTo(404);
            assertThat(mapper.readTree(foreign.getBody()).path("message"))
                    .isEqualTo(mapper.readTree(missing.getBody()).path("message"));
        }
        headers.set("X-Merchant-Id", b.getId().toString());
        assertThat(status(BASE, headers)).isEqualTo(403);
    }

    @Test
    void completedPayoutsAndTheReturnedLineOfAFailedOne() throws Exception {
        payoutService.settle(CYCLE_1, Set.of(payoutA));
        UUID returnJournal = (UUID) payout(payoutA).get("failed_journal_id");
        jdbc.update("UPDATE journals SET posted_at = ? WHERE id = ?", Timestamp.from(T0.plusSeconds(200)), returnJournal);
        UUID second = payoutOf(payoutService.createPayouts(CYCLE_2), a);
        payoutService.settle(CYCLE_2, Set.of());
        HttpHeaders headers = merchantHeaders();

        // Newest cycle first, one per page.
        JsonNode first = data(get(BASE + "?size=1", headers));
        assertThat(first.path("totalElements").asInt()).isEqualTo(2);
        assertThat(first.path("content").get(0).path("payoutId").asText()).isEqualTo(second.toString());
        assertThat(first.path("content").get(0).path("status").asText()).isEqualTo("PAID");
        assertThat(first.path("content").get(0).path("completedAt").isNull()).isFalse();
        JsonNode older = data(get(BASE + "?size=1&page=1", headers)).path("content").get(0);
        assertThat(older.path("payoutId").asText()).isEqualTo(payoutA.toString());
        assertThat(older.path("status").asText()).isEqualTo("FAILED");

        JsonNode returned = data(get(BASE + "/" + second + "/items", headers)).path("content");
        assertThat(returned.size()).isEqualTo(1);
        assertThat(returned.get(0).path("sourceType").asText()).isEqualTo("SETTLEMENT");
        assertThat(returned.get(0).path("journalId").asText()).isEqualTo(returnJournal.toString());
        assertThat(returned.get(0).path("returnedPayoutId").asText()).isEqualTo(payoutA.toString());
        assertThat(returned.get(0).path("paymentId").isNull()).isTrue();
        assertThat(returned.get(0).path("refundId").isNull()).isTrue();
    }

    @Test
    void adminMustNameTheMerchantAndCanReadASuspendedOne() throws Exception {
        HttpHeaders headers = adminHeaders();
        for (String path : List.of(ADMIN, ADMIN + "/" + payoutB, ADMIN + "/" + payoutB + "/items")) {
            assertThat(status(path, headers)).as(path).isEqualTo(400);
        }
        assertThat(status(ADMIN + "?merchantId=invalid", headers)).isEqualTo(400);
        assertThat(status(ADMIN + "/" + payoutB + "?merchantId=" + a.getId(), headers)).isEqualTo(404);
        assertThat(status(ADMIN + "/" + payoutB + "/items?merchantId=" + a.getId(), headers)).isEqualTo(404);

        jdbc.update("UPDATE merchants SET status = 'SUSPENDED' WHERE id = ?", b.getId());
        JsonNode list = data(get(ADMIN + "?merchantId=" + b.getId(), headers));
        assertThat(list.path("totalElements").asInt()).isEqualTo(1);
        assertThat(list.path("content").get(0).path("payoutId").asText()).isEqualTo(payoutB.toString());
    }

    @Test
    void pagesAreBoundedAndUnknownParametersAreRejected() throws Exception {
        HttpHeaders headers = merchantHeaders();
        for (String path : List.of(BASE, BASE + "/" + payoutA + "/items")) {
            for (String query : List.of("size=101", "size=0", "page=-1", "page=101", "sortBy=amountCents", "merchantId=" + b.getId())) {
                assertThat(status(path + "?" + query, headers)).as(path + "?" + query).isEqualTo(400);
            }
        }
        assertThat(status(BASE + "/" + payoutA + "?expand=items", headers)).isEqualTo(400);
        assertThat(status(BASE + "/not-a-uuid", headers)).isEqualTo(400);
        JsonNode second = data(get(BASE + "/" + payoutA + "/items?size=1&page=1", headers));
        assertThat(second.path("totalElements").asInt()).isEqualTo(2);
        assertThat(second.path("content").get(0).path("refundId").asText()).isEqualTo(refund.toString());
    }

    @Test
    void balanceFollowsAPayoutThroughInTransitPaidAndADeficit() throws Exception {
        HttpHeaders headers = merchantHeaders();
        long due = captureNet(10_000) - refundNet(3_000);
        assertBalance(headers, 0, due);

        payoutService.settle(CYCLE_1, Set.of());
        assertBalance(headers, 0, 0);

        // A refund after the payout leaves the merchant owing: the balance is negative and nothing is in transit.
        refund(a, capture, 7_000, T0.plusSeconds(200));
        assertBalance(headers, -refundNet(7_000), 0);
        payoutService.createPayouts(CYCLE_2);
        assertBalance(headers, -refundNet(7_000), 0);

        capture(a, 20_000, T0.plusSeconds(400));
        payoutService.createPayouts(T0.plusSeconds(500));
        assertBalance(headers, 0, captureNet(20_000) - refundNet(7_000));
        payoutService.settle(T0.plusSeconds(500), Set.of(latestPayout()));
        assertBalance(headers, captureNet(20_000) - refundNet(7_000), 0);
        assertInvariants();
    }

    private void assertBalance(HttpHeaders headers, long available, long inTransit) throws Exception {
        JsonNode balance = data(get("/v1/ledger/balance", headers));
        assertThat(balance.path("availableBalanceCents").asLong()).as("available").isEqualTo(available)
                .isEqualTo(liabilityBalance(a.getId()));
        assertThat(balance.path("inTransitCents").asLong()).as("in transit").isEqualTo(inTransit);
    }

    private UUID latestPayout() {
        return jdbc.queryForObject("SELECT id FROM payouts WHERE merchant_id = ? ORDER BY cutoff DESC LIMIT 1", UUID.class, a.getId());
    }

    private static UUID payoutOf(List<CreateOutcome> outcomes, Merchant merchant) {
        return outcomes.stream().filter(o -> o.merchantId().equals(merchant.getId())).findFirst().orElseThrow().payoutId();
    }

    private HttpHeaders merchantHeaders() {
        HttpHeaders headers = security().login(merchantUser).headers();
        headers.set("X-Merchant-Id", a.getId().toString());
        return headers;
    }

    private HttpHeaders adminHeaders() {
        return security().login(adminUser).headers();
    }

    private ResponseEntity<String> exchange(String path, HttpMethod method, HttpHeaders headers) {
        return http.exchange(path, method, new HttpEntity<>(method == HttpMethod.GET ? null : "{}", headers), String.class);
    }

    private ResponseEntity<String> get(String path, HttpHeaders headers) {
        return exchange(path, HttpMethod.GET, headers);
    }

    private int status(String path, HttpHeaders headers) {
        return get(path, headers).getStatusCode().value();
    }

    private JsonNode data(ResponseEntity<String> response) throws Exception {
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        return mapper.readTree(response.getBody()).path("data");
    }
}
