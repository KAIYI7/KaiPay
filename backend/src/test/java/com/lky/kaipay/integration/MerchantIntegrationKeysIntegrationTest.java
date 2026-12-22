package com.lky.kaipay.integration;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.lky.kaipay.merchant.domain.MerchantStatus;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.Attribution;
import com.lky.kaipay.payment.api.dto.CreatePaymentRequest;
import com.lky.kaipay.payment.service.PaymentService;
import com.lky.kaipay.security.SecurityHttpFixtures;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Keys made in the portal, driven through real sessions and real machine requests, next to one operator binding. */
class MerchantIntegrationKeysIntegrationTest extends AbstractMerchantIntegrationTest {
    private static final UUID OPERATOR_MERCHANT = UUID.randomUUID();

    @Autowired private PaymentService core;
    @Autowired private PlatformTransactionManager transactions;

    @DynamicPropertySource static void switches(DynamicPropertyRegistry registry) {
        registry.add("kaipay.integrations.merchant-managed", () -> true);
        registry.add("kaipay.integrations.enabled", () -> true);
        String binding = "kaipay.integrations.bindings[0].";
        registry.add(binding + "integration-id", () -> UUID.randomUUID().toString());
        registry.add(binding + "merchant-id", OPERATOR_MERCHANT::toString);
        registry.add(binding + "customer-id", () -> UUID.randomUUID().toString());
        registry.add(binding + "enabled", () -> false);
        registry.add(binding + "keys[0].key-id", () -> "operator");
        registry.add(binding + "keys[0].sha256", () -> "a".repeat(64));
    }

    @Test void aNewKeyWorksAtOnceAndOnlyForItsOwnMerchant() {
        assertThat(settings(shopUser)).isEqualTo(json("{\"enabled\":true,\"operatorManaged\":false,\"merchantId\":\""
                + shop.merchantId() + "\",\"integrationId\":null,\"keys\":[]}"));
        var response = browser(HttpMethod.POST, KEYS, null, shopUser);
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        assertThat(response.getHeaders().getCacheControl()).contains("no-store");
        JsonNode created = data(response);
        String credential = created.path("credential").asText();
        String keyId = created.path("key").path("keyId").asText();
        assertThat(keyId).matches("m_[0-9a-f]{16}");
        assertThat(credential).matches("kp_int_" + keyId + "\\.[A-Za-z0-9_-]{43}");

        UUID reference = UUID.randomUUID();
        var put = put(credential, reference, 863);
        assertThat(put.statusCode()).as(put.body()).isEqualTo(200);
        String payment = json(put.body()).path("data").path("paymentId").asText();
        var stored = jdbc.queryForMap("SELECT merchant_id, customer_id, idempotency_key FROM payments WHERE id = ?::uuid", payment);
        assertThat(stored).containsEntry("merchant_id", shop.merchantId()).containsEntry("customer_id", shop.customerId())
                .containsEntry("idempotency_key", "int1:" + created.path("integrationId").asText() + ":" + reference);
        assertThat(json(get(credential, reference).body()).path("data").path("paymentId").asText()).isEqualTo(payment);

        String foreign = createKey(otherUser).path("credential").asText();
        assertThat(get(foreign, reference).statusCode()).isEqualTo(404);
        assertThat(json(put(foreign, reference, 863).body()).path("data").path("paymentId").asText()).isNotEmpty().isNotEqualTo(payment);

        JsonNode key = settings(shopUser).path("keys").get(0);
        assertThat(key.path("keyId").asText()).isEqualTo(keyId);
        assertThat(key.path("createdBy").path("username").asText()).startsWith("fixture-");
        assertThat(key.path("revokedAt").isNull()).isTrue();
    }

    @Test void twoKeysOverlapForRotationAndARevokedOneStopsAtOnce() {
        JsonNode first = createKey(shopUser);
        JsonNode second = createKey(shopUser);
        assertThat(second.path("integrationId")).isEqualTo(first.path("integrationId"));
        UUID reference = UUID.randomUUID();
        String payment = json(put(first.path("credential").asText(), reference, 500).body()).path("data").path("paymentId").asText();
        assertThat(json(put(second.path("credential").asText(), reference, 500).body()).path("data").path("paymentId").asText())
                .isEqualTo(payment);
        var third = browser(HttpMethod.POST, KEYS, null, shopUser);
        assertThat(third.getStatusCode().value()).isEqualTo(409);
        assertThat(third.getBody()).contains("already 2 active keys");

        String old = first.path("key").path("keyId").asText();
        assertThat(revoke(otherUser, old).getStatusCode().value()).as("another merchant's key").isEqualTo(404);
        assertThat(get(first.path("credential").asText(), reference).statusCode()).isEqualTo(200);
        JsonNode revoked = data(revoke(shopUser, old));
        assertThat(revoked.path("revokedAt").isNull()).isFalse();
        assertThat(revoked.path("revokedBy").path("username").asText()).startsWith("fixture-");
        assertThat(get(first.path("credential").asText(), reference).statusCode()).isEqualTo(401);
        assertThat(get(second.path("credential").asText(), reference).statusCode()).isEqualTo(200);
        assertThat(revoke(shopUser, old).getStatusCode().value()).isEqualTo(409);
        assertThat(revoke(shopUser, "m_0000000000000000").getStatusCode().value()).isEqualTo(404);

        createKey(shopUser);
        assertThat(settings(shopUser).path("keys").findValuesAsText("keyId")).hasSize(3).last().isEqualTo(old);
    }

    @Test void everyUselessKeyGetsTheSameAnswer() {
        String credential = createKey(shopUser).path("credential").asText();
        String revoked = createKey(shopUser).path("credential").asText();
        revoke(shopUser, revoked.substring(7, revoked.indexOf('.')));
        String secret = credential.substring(credential.indexOf('.'));
        UUID reference = UUID.randomUUID();
        var answers = new ArrayList<String>();
        for (String useless : List.of(revoked, "kp_int_m_0000000000000000" + secret, "kp_int_operator" + secret,
                credential.substring(0, credential.indexOf('.')) + revoked.substring(revoked.indexOf('.')))) {
            var response = get(useless, reference);
            answers.add(response.statusCode() + response.body() + response.headers().firstValue("WWW-Authenticate"));
        }
        assertThat(answers.getFirst()).startsWith("401").endsWith("Optional[Bearer]");
        assertThat(answers).containsOnly(answers.getFirst());
    }

    @Test void aSuspendedMerchantIsRefusedAndTheOperatorCanRevokeItsKeysMeanwhile() {
        String credential = createKey(shopUser).path("credential").asText();
        var by = new Attribution("operator", "TEST");
        lifecycle.changeStatus(shop.merchantId(), MerchantStatus.ACTIVE, MerchantStatus.SUSPENDED, by);
        assertThat(get(credential, UUID.randomUUID()).statusCode()).isEqualTo(403);
        for (var refused : List.of(browser(HttpMethod.GET, SETTINGS, null, shopUser), browser(HttpMethod.POST, KEYS, null, shopUser),
                revoke(shopUser, credential.substring(7, credential.indexOf('.'))))) {
            assertThat(refused.getStatusCode().value()).isEqualTo(403);
        }
        lifecycle.changeStatus(shop.merchantId(), MerchantStatus.SUSPENDED, MerchantStatus.ACTIVE, by);
        assertThat(get(credential, UUID.randomUUID()).statusCode()).isEqualTo(404);

        lifecycle.changeStatus(shop.merchantId(), MerchantStatus.ACTIVE, MerchantStatus.SUSPENDED, by);
        assertThat(new IntegrationKeyStore(jdbc).revokeAll(shop.merchantId(), "operator", "TEST").orElseThrow()).hasSize(1);
        lifecycle.changeStatus(shop.merchantId(), MerchantStatus.SUSPENDED, MerchantStatus.ACTIVE, by);
        assertThat(get(credential, UUID.randomUUID()).statusCode()).isEqualTo(401);
        JsonNode key = settings(shopUser).path("keys").get(0);
        assertThat(key.path("revokedAt").isNull()).isFalse();
        assertThat(key.path("revokedBy").isNull()).isTrue();
    }

    @Test void onlyAMemberWithACsrfTokenReachesTheSettings() {
        String keyId = createKey(shopUser).path("key").path("keyId").asText();
        var anonymous = new SecurityHttpFixtures.Browser();
        security().refresh(anonymous);
        HttpHeaders nobody = anonymous.headers();
        nobody.set("X-Merchant-Id", shop.merchantId().toString());
        HttpHeaders administrator = security().adminHeaders();
        administrator.set("X-Merchant-Id", shop.merchantId().toString());
        HttpHeaders foreign = new HttpHeaders();
        foreign.putAll(otherUser);
        foreign.set("X-Merchant-Id", shop.merchantId().toString());
        HttpHeaders withoutToken = new HttpHeaders();
        withoutToken.putAll(shopUser);
        withoutToken.remove("X-CSRF-TOKEN");
        for (var route : List.of(Map.entry(HttpMethod.GET, SETTINGS), Map.entry(HttpMethod.POST, KEYS),
                Map.entry(HttpMethod.POST, KEYS + "/" + keyId + "/revoke"))) {
            for (var user : Map.of(nobody, 401, administrator, 403, foreign, 403).entrySet()) {
                assertThat(browser(route.getKey(), route.getValue(), null, user.getKey()).getStatusCode().value())
                        .as(route + " " + user.getValue()).isEqualTo(user.getValue());
            }
            if (route.getKey() == HttpMethod.POST) {
                assertThat(browser(route.getKey(), route.getValue(), null, withoutToken).getStatusCode().value()).isEqualTo(403);
            }
        }
        HttpHeaders noMerchant = new HttpHeaders();
        noMerchant.putAll(shopUser);
        noMerchant.remove("X-Merchant-Id");
        assertThat(browser(HttpMethod.POST, KEYS, null, noMerchant).getStatusCode().value()).isEqualTo(400);
        assertThat(count("merchant_integration_keys WHERE revoked_at IS NULL")).isEqualTo(1);
    }

    @Test void aKeyCannotManageKeysAndASessionCannotUseTheMachineApi() {
        JsonNode created = createKey(shopUser);
        String credential = created.path("credential").asText();
        for (String[] route : new String[][] {{"GET", SETTINGS}, {"POST", KEYS},
                {"POST", KEYS + "/" + created.path("key").path("keyId").asText() + "/revoke"}, {"GET", "/v1/payments"}}) {
            assertThat(machine(route[0], route[1], credential, null).statusCode()).as(route[1]).isEqualTo(403);
        }
        String reference = "/v1/integrations/payments/" + UUID.randomUUID();
        assertThat(browser(HttpMethod.GET, reference, null, shopUser).getStatusCode().value()).isEqualTo(401);
        // Even together: the machine API refuses any request that carries a cookie.
        assertThat(browser(HttpMethod.GET, reference, null, shopUser, "Authorization", "Bearer " + credential)
                .getStatusCode().value()).isEqualTo(401);
        assertThat(count("merchant_integration_keys WHERE revoked_at IS NULL")).isEqualTo(1);
    }

    /** One payment under another merchant's integration ID would make that integration look rebound, and block it. */
    @Test void aBrowserCannotBlockAnotherMerchantsIntegration() {
        JsonNode created = createKey(shopUser);
        String integration = created.path("integrationId").asText();
        String credential = created.path("credential").asText();
        for (String key : List.of("int1:" + integration + ":x", "int1:" + integration + ":" + UUID.randomUUID(), "int1:")) {
            assertThat(pay(otherUser, other, key).getStatusCode().value()).as(key).isEqualTo(400);
            assertThat(pay(shopUser, shop, key).getStatusCode().value()).as(key).isEqualTo(400);
        }
        assertThat(count("payments WHERE idempotency_key LIKE 'int1:" + integration + "%'")).isZero();
        UUID reference = UUID.randomUUID();
        assertThat(put(credential, reference, 100).statusCode()).isEqualTo(200);

        // What the rule prevents: the same payment written past it.
        core.createPayment(other.merchantId(), "int1:" + integration + ":x", CreatePaymentRequest.builder()
                .customerId(other.customerId()).amountCents(1L).currency("MYR").metadata(Map.of()).build());
        assertThat(get(credential, reference).statusCode()).isEqualTo(403);
    }

    @Test void peopleSeeIntegrationPaymentsButCannotCaptureOrRefundThem() {
        String credential = createKey(shopUser).path("credential").asText();
        String integrated = json(put(credential, UUID.randomUUID(), 900).body()).path("data").path("paymentId").asText();
        String ordinary = data(pay(shopUser, shop, "ordinary-" + UUID.randomUUID())).path("id").asText();
        jdbc.update("UPDATE payments SET status = 'AUTHORIZED' WHERE id IN (?::uuid, ?::uuid)", integrated, ordinary);
        var refund = Map.of("amountCents", 100, "reason", "Test");

        assertThat(browser(HttpMethod.GET, "/v1/payments/" + integrated, null, shopUser).getStatusCode().value()).isEqualTo(200);
        var capture = browser(HttpMethod.POST, "/v1/payments/" + integrated + "/capture", null, shopUser);
        assertThat(capture.getStatusCode().value()).isEqualTo(409);
        assertThat(capture.getBody()).contains("read-only here");
        assertThat(browser(HttpMethod.POST, "/v1/payments/" + ordinary + "/capture", null, shopUser).getStatusCode().value()).isEqualTo(200);

        jdbc.update("UPDATE payments SET status = 'CAPTURED' WHERE id = ?::uuid", integrated);
        assertThat(browser(HttpMethod.POST, "/v1/payments/" + integrated + "/refunds", refund, shopUser, "Idempotency-Key", "r1")
                .getStatusCode().value()).isEqualTo(409);
        assertThat(browser(HttpMethod.POST, "/v1/payments/" + integrated + "/capture", null, shopUser).getStatusCode().value()).isEqualTo(409);
        assertThat(count("refunds WHERE payment_id = '" + integrated + "'")).isZero();
        assertThat(count("journals WHERE merchant_id = '" + shop.merchantId() + "'")).as("only the ordinary capture").isEqualTo(1);
        assertThat(browser(HttpMethod.POST, "/v1/payments/" + UUID.randomUUID() + "/capture", null, shopUser)
                .getStatusCode().value()).isEqualTo(404);
    }

    @Test void theCredentialIsNeitherStoredNorLoggedNorShownAgain() {
        Queue<String> logs = new ConcurrentLinkedQueue<>();
        var capture = new AppenderBase<ILoggingEvent>() {
            @Override protected void append(ILoggingEvent event) { logs.add(event.getFormattedMessage()); }
        };
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        capture.start();
        root.addAppender(capture);
        String credential;
        String keyId;
        try {
            JsonNode created = createKey(shopUser);
            credential = created.path("credential").asText();
            keyId = created.path("key").path("keyId").asText();
            put(credential, UUID.randomUUID(), 100);
            settings(shopUser);
            revoke(shopUser, keyId);
            get(credential, UUID.randomUUID());
        } finally {
            root.detachAppender(capture);
            capture.stop();
        }
        String secret = credential.substring(credential.indexOf('.') + 1);
        byte[] raw = java.util.Base64.getUrlDecoder().decode(secret);
        String stored = jdbc.queryForObject("SELECT string_agg(to_jsonb(k)::text, '') FROM merchant_integration_keys k", String.class);
        for (String form : List.of(secret, java.util.HexFormat.of().formatHex(raw))) {
            assertThat(stored).doesNotContain(form);
            assertThat(settings(shopUser).toString()).doesNotContain(form);
            assertThat(logs).noneMatch(line -> line.contains(form));
        }
        assertThat(logs).anyMatch(line -> line.startsWith("Integration key created") && line.contains(keyId))
                .anyMatch(line -> line.startsWith("Integration key revoked") && line.contains(keyId));
    }

    @Test void aMerchantWithAnOperatorBindingOrWithoutADefaultCustomerGetsNoKey() {
        jdbc.update("INSERT INTO merchants (id, name, status) VALUES (?, 'Integration key test operator', 'ACTIVE')", OPERATOR_MERCHANT);
        HttpHeaders user = security().merchantHeaders(OPERATOR_MERCHANT);
        assertThat(settings(user).path("operatorManaged").asBoolean()).isTrue();
        assertThat(browser(HttpMethod.POST, KEYS, null, user).getBody()).contains("An operator manages this merchant's integration");

        UUID bare = UUID.randomUUID();
        jdbc.update("INSERT INTO merchants (id, name, status) VALUES (?, 'Integration key test bare', 'ACTIVE')", bare);
        var refused = browser(HttpMethod.POST, KEYS, null, security().merchantHeaders(bare));
        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(refused.getBody()).contains("no default customer");
        assertThat(count("merchant_integrations")).isZero();
    }

    @Test void anUnreadableKeyTableIsNotAVerdictOnTheKey() {
        String credential = createKey(shopUser).path("credential").asText();
        jdbc.execute("ALTER TABLE merchant_integration_keys RENAME TO merchant_integration_keys_away");
        try {
            var response = get(credential, UUID.randomUUID());
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(json(response.body()).path("code").asText()).isEqualTo("TEMPORARILY_UNAVAILABLE");
        } finally {
            jdbc.execute("ALTER TABLE merchant_integration_keys_away RENAME TO merchant_integration_keys");
        }
        assertThat(get(credential, UUID.randomUUID()).statusCode()).isEqualTo(404);
    }

    @Test void twoRequestsAtOnceNeverMakeAThirdActiveKey() throws Exception {
        createKey(shopUser);
        assertThat(together("SELECT 1 FROM merchant_integrations FOR UPDATE")).containsExactlyInAnyOrder(201, 409);
        assertThat(count("merchant_integration_keys WHERE revoked_at IS NULL")).isEqualTo(2);
    }

    @Test void twoFirstKeysAtOnceShareOneIntegration() throws Exception {
        // Both wait for the merchant row, which the new integration refers to.
        assertThat(together("SELECT 1 FROM merchants WHERE id = '" + shop.merchantId() + "' FOR UPDATE")).containsExactly(201, 201);
        assertThat(count("merchant_integrations")).isEqualTo(1);
        assertThat(count("merchant_integration_keys")).isEqualTo(2);
    }

    @Test void aKeyIsNotMadeForAMerchantSuspendedMeanwhile() throws Exception {
        assertThat(together("UPDATE merchants SET status = 'SUSPENDED' WHERE id = '" + shop.merchantId() + "'", true))
                .containsExactly(409, 409);
        assertThat(count("merchant_integration_keys")).isZero();
    }

    /** The operator's command must not miss the very first key, whose integration row nobody else can see yet. */
    @Test void revokingAllKeysWaitsForOneBeingCreated() throws Exception {
        UUID user = jdbc.queryForObject("SELECT user_id FROM demo_merchant_memberships WHERE merchant_id = ?", UUID.class, shop.merchantId());
        UUID integration = UUID.randomUUID();
        try (var pool = Executors.newSingleThreadExecutor();
             var creator = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            creator.setAutoCommit(false);
            Future<java.util.Optional<List<String>>> revoked;
            try (var statement = creator.createStatement()) {
                // The locks and rows of createKey, held open.
                statement.execute("SELECT status FROM merchants WHERE id = '" + shop.merchantId() + "' FOR SHARE");
                statement.execute("INSERT INTO merchant_integrations VALUES ('" + integration + "', '" + shop.merchantId() + "', '"
                        + shop.customerId() + "', '" + user + "', now())");
                statement.execute("INSERT INTO merchant_integration_keys (key_id, integration_id, secret_sha256, created_by, created_at) "
                        + "VALUES ('m_0123456789abcdef', '" + integration + "', sha256('x'), '" + user + "', now())");
                revoked = pool.submit(() -> new TransactionTemplate(transactions).execute(status ->
                        new IntegrationKeyStore(jdbc).revokeAll(shop.merchantId(), "operator", "TEST")));
                awaitBlocked(1);
                creator.commit();
            } finally {
                creator.rollback();
            }
            assertThat(revoked.get(20, TimeUnit.SECONDS).orElseThrow()).containsExactly("m_0123456789abcdef");
        }
    }

    @Test void aClockThatWasSetBackDoesNotPreventRevoking() {
        for (boolean operator : List.of(false, true)) {
            String keyId = createKey(shopUser).path("key").path("keyId").asText();
            jdbc.execute("ALTER TABLE merchant_integration_keys DISABLE TRIGGER USER");
            jdbc.update("UPDATE merchant_integration_keys SET created_at = now() + interval '10 minutes' WHERE key_id = ?", keyId);
            jdbc.execute("ALTER TABLE merchant_integration_keys ENABLE TRIGGER USER");
            if (operator) assertThat(new IntegrationKeyStore(jdbc).revokeAll(shop.merchantId(), "operator", "TEST").orElseThrow()).containsExactly(keyId);
            else assertThat(revoke(shopUser, keyId).getStatusCode().value()).isEqualTo(200);
        }
    }

    private void awaitBlocked(int requests) {
        await().atMost(java.time.Duration.ofSeconds(10)).until(() -> count("pg_stat_activity WHERE datname = "
                + "current_database() AND cardinality(pg_blocking_pids(pid)) > 0") >= requests);
    }

    private List<Integer> together(String lock) throws Exception {
        return together(lock, false);
    }

    /** Two create requests that both wait behind the held statement, so they really overlap. */
    private List<Integer> together(String lock, boolean commit) throws Exception {
        try (var pool = Executors.newFixedThreadPool(2);
             var holder = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            holder.setAutoCommit(false);
            List<Future<Integer>> calls = new ArrayList<>();
            try (var statement = holder.createStatement()) {
                statement.execute(lock);
                for (int i = 0; i < 2; i++) {
                    calls.add(pool.submit(() -> browser(HttpMethod.POST, KEYS, null, shopUser).getStatusCode().value()));
                }
                awaitBlocked(2);
                if (commit) holder.commit();
            } finally {
                holder.rollback();
            }
            var statuses = new ArrayList<Integer>();
            for (var call : calls) statuses.add(call.get(20, TimeUnit.SECONDS));
            return statuses;
        }
    }
}
