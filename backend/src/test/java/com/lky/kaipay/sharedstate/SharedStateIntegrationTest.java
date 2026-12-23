package com.lky.kaipay.sharedstate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.AbstractPostgresIntegrationTest;
import com.lky.kaipay.KaiPayApplication;
import com.lky.kaipay.security.SecurityHttpFixtures.Account;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * Two instances of KaiPay on one PostgreSQL, one Kafka and one Redis whose user may do only what docs/security.md lists.
 * Every simulated client has its own address, which also tests the trusted proxy: without it all would share one budget.
 */
@DirtiesContext
class SharedStateIntegrationTest extends AbstractPostgresIntegrationTest {
    /** The rule in docs/security.md. */
    private static final String RULES = "~kaipay:* -@all +client|setinfo +hgetall +hmset +exists +del +rename "
            + "+pexpireat +eval +evalsha +get +incr +pexpire +pttl";
    private static final String PASSWORD = UUID.randomUUID().toString(), ADMIN = UUID.randomUUID().toString();
    private static final byte[] SECRET = UUID.randomUUID().toString().substring(0, 32).getBytes(StandardCharsets.US_ASCII);
    private static final UUID INTEGRATION = UUID.randomUUID(), MACHINE_MERCHANT = UUID.randomUUID(), MACHINE_CUSTOMER = UUID.randomUUID();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final int REDIS_PORT = freePort();
    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:8.12.2-alpine"))
            .withCopyToContainer(Transferable.of("user default off\nuser kaipay on >" + PASSWORD + " " + RULES
                    + "\nuser admin on >" + ADMIN + " ~* &* +@all\n"), "/users.acl")
            .withCommand("redis-server", "--save", "", "--appendonly", "no", "--maxmemory", "32mb",
                    "--maxmemory-policy", "noeviction", "--aclfile", "/users.acl");
    private static ConfigurableApplicationContext second;
    /** Both instances remember an address for a minute, so no two tests may use the same. */
    private static int clients;

    @LocalServerPort private int firstPort;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper mapper;
    @Autowired private SessionRepository<?> firstSessions;
    @Autowired private SharedLimits firstLimits;
    private int secondPort;

    // --- Setup: instance B starts while Redis is down, A while it is up ---

    @DynamicPropertySource static void sharedState(DynamicPropertyRegistry registry) { settings().forEach((name, value) -> registry.add(name, () -> value)); }

    private static Map<String, Object> settings() {
        var settings = new LinkedHashMap<String, Object>();
        settings.put("kaipay.shared-state.mode", "redis");
        settings.put("kaipay.shared-state.redis.host", "127.0.0.1");
        settings.put("kaipay.shared-state.redis.port", REDIS_PORT);
        settings.put("kaipay.shared-state.redis.password", PASSWORD);
        settings.put("kaipay.security.trusted-proxy", "127.0.0.1");
        settings.put("kaipay.security.login.peer-attempts", 10);
        settings.put("kaipay.integrations.enabled", true);
        settings.put("kaipay.integrations.merchant-managed", true);
        settings.put("kaipay.checkout.page-origin", "http://localhost:28081");
        settings.put("kaipay.integrations.bindings[0].integration-id", INTEGRATION);
        settings.put("kaipay.integrations.bindings[0].merchant-id", MACHINE_MERCHANT);
        settings.put("kaipay.integrations.bindings[0].customer-id", MACHINE_CUSTOMER);
        settings.put("kaipay.integrations.bindings[0].enabled", true);
        settings.put("kaipay.integrations.bindings[0].keys[0].key-id", "shared");
        settings.put("kaipay.integrations.bindings[0].keys[0].sha256", sha256(SECRET));
        return settings;
    }

    @BeforeAll static void startTheSecondInstanceBeforeRedis() throws Exception {
        var settings = settings();
        settings.put("server.port", 0);
        settings.put("management.server.port", 0);
        settings.put("spring.datasource.url", postgres.getJdbcUrl());
        settings.put("spring.datasource.username", postgres.getUsername());
        settings.put("spring.datasource.password", postgres.getPassword());
        settings.put("spring.kafka.bootstrap-servers", KAFKA_CONTAINER.getBootstrapServers());
        settings.put("kaipay.outbox.poll-interval-ms", 3600000);
        second = new SpringApplicationBuilder(KaiPayApplication.class).profiles("test", "local", "metrics")
                .run(settings.entrySet().stream().map(entry -> "--" + entry.getKey() + "=" + entry.getValue()).toArray(String[]::new));
        String url = "http://127.0.0.1:" + second.getEnvironment().getProperty("local.server.port") + "/v1/auth/csrf";
        assertThat(CLIENT.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString()).statusCode())
                .as("KaiPay starts without Redis").isEqualTo(503);
        REDIS.setPortBindings(List.of("127.0.0.1:" + REDIS_PORT + ":6379"));
        REDIS.start();
    }

    @Test void theSecondInstanceIsKaiPayAsItIsPackaged() {
        assertThat(second.getBeansOfType(Answer.class)).as("no helper of a test").isEmpty();
    }

    @AfterAll static void stopTheSecondInstance() {
        if (second != null) second.close();
        REDIS.stop();
    }

    @BeforeEach void everythingWorks() {
        secondPort = Integer.parseInt(second.getEnvironment().getProperty("local.server.port"));
        admin("FLUSHALL");
        seed(MACHINE_MERCHANT, MACHINE_CUSTOMER);
        for (int port : List.of(firstPort, secondPort)) recovered(port);
    }

    @AfterEach void restoreRedis() {
        Interruption.when = null;
        var state = REDIS.getDockerClient().inspectContainerCmd(REDIS.getContainerId()).exec().getState();
        if (Boolean.TRUE.equals(state.getPaused())) resume();
        if (!Boolean.TRUE.equals(state.getRunning())) start();
        admin("CONFIG", "SET", "maxmemory", "32mb");
        String mine = "(SELECT id FROM merchants WHERE name = 'Shared state test')";
        for (String table : List.of("integration_checkouts", "merchant_integration_keys", "merchant_integrations")) jdbc.update("DELETE FROM " + table);
        jdbc.update("DELETE FROM payment_events_outbox WHERE aggregate_id IN (SELECT id::text FROM payments WHERE merchant_id IN " + mine + ")");
        for (String table : List.of("idempotency_records", "payments", "customers", "demo_merchant_memberships")) {
            jdbc.update("DELETE FROM " + table + " WHERE merchant_id IN " + mine);
        }
        jdbc.update("DELETE FROM merchants WHERE name = 'Shared state test'");
    }

    private void seed(UUID merchant, UUID customer) {
        jdbc.update("INSERT INTO merchants(id,name,api_key_hash,status) VALUES (?,'Shared state test',?,'ACTIVE')", merchant, merchant.toString());
        jdbc.update("INSERT INTO customers(id,merchant_id,email,full_name) VALUES (?,?,'shared@example.test','Shared')", customer, merchant);
    }

    // --- Sessions ---

    @Test void aSessionWorksOnBothInstancesAndEndsOnBoth() throws Exception {
        UUID merchant = UUID.randomUUID(), customer = UUID.randomUUID();
        seed(merchant, customer);
        var browser = signedIn(firstPort, security().provision("MERCHANT", true, merchant));
        browser.merchant = merchant;

        assertThat(browser.get(secondPort, "/v1/auth/me").statusCode()).isEqualTo(200);
        var created = browser.pay(secondPort, customer, "shared-" + merchant);
        assertThat(created.statusCode()).as(created.body()).isIn(200, 201, 202);
        var repeated = browser.pay(firstPort, customer, "shared-" + merchant);
        assertThat(data(repeated).path("id").asText()).as("the same key on the other instance").isEqualTo(data(created).path("id").asText());

        assertThat(browser.post(secondPort, "/v1/auth/logout", "").statusCode()).isEqualTo(204);
        for (int port : List.of(firstPort, secondPort)) assertThat(browser.get(port, "/v1/auth/me").statusCode()).isEqualTo(401);
    }

    @Test void signingInReplacesTheSessionIdOnBothInstances() throws Exception {
        var account = security().provision("ADMIN", true);
        var browser = new Browser();
        browser.token(firstPort);
        var before = browser.copy();
        assertThat(browser.signIn(secondPort, account).statusCode()).isEqualTo(204);
        assertThat(browser.cookie).isNotEqualTo(before.cookie);
        for (int port : List.of(firstPort, secondPort)) {
            assertThat(browser.get(port, "/v1/auth/me").statusCode()).isEqualTo(200);
            assertThat(before.get(port, "/v1/auth/me").statusCode()).isEqualTo(401);
        }
    }

    @Test void theCookieAndTheIdleTimeoutAreThoseOfOneInstance() throws Exception {
        var browser = new Browser();
        var response = browser.get(firstPort, "/v1/auth/csrf");
        assertThat(response.headers().firstValue("Set-Cookie").orElseThrow())
                .startsWith("JSESSIONID=").contains("Path=/", "HttpOnly", "SameSite=Strict").doesNotContain("Domain=", "Max-Age", "Expires");
        assertThat(secondsLeft(browser)).isBetween(1190L, 1210L);
    }

    @Test void aSessionInUseStaysAndAnExpiredOneIsRefusedOnBothInstances() throws Exception {
        UUID merchant = UUID.randomUUID(), customer = UUID.randomUUID();
        seed(merchant, customer);
        var browser = signedIn(firstPort, security().provision("MERCHANT", true, merchant));
        browser.merchant = merchant;
        String key = "kaipay:sessions:" + browser.id();
        String payments = "SELECT count(*) FROM payments WHERE merchant_id = ?";

        for (int port : List.of(firstPort, secondPort)) {
            assertThat(admin("EXPIRE", key, "60").strip()).isEqualTo("1");
            assertThat(browser.get(port, "/v1/auth/me").statusCode()).isEqualTo(200);
            assertThat(secondsLeft(browser)).as("each use starts the 20 minutes again").isBetween(1190L, 1210L);
        }
        assertThat(browser.pay(firstPort, customer, "active-" + merchant).statusCode()).as("this session can pay").isIn(200, 201, 202);
        assertThat(jdbc.queryForObject(payments, Integer.class, merchant)).isEqualTo(1);

        assertThat(admin("PEXPIRE", key, "1").strip()).isEqualTo("1");
        assertThat(admin("EXISTS", key).strip()).as("the session has expired").isEqualTo("0");
        String cookie = browser.cookie, token = browser.token;
        for (int port : List.of(firstPort, secondPort)) {
            assertThat(browser.get(port, "/v1/auth/me").statusCode()).isEqualTo(401);
            browser.cookie = cookie;
            assertThat(browser.token).isEqualTo(token);
            assertThat(browser.pay(port, customer, "expired-" + merchant).statusCode()).isEqualTo(401);
            browser.cookie = cookie;
        }
        assertThat(jdbc.queryForObject(payments, Integer.class, merchant)).as("no payment was created").isEqualTo(1);
        assertThat(admin("EXISTS", key).strip()).as("nothing brought the session back").isEqualTo("0");
    }

    @Test void aDisabledAccountLosesItsSessionOnBothInstances() throws Exception {
        var account = security().provision("ADMIN", true);
        var one = signedIn(firstPort, account);
        var two = signedIn(secondPort, account);
        String[] sessions = {one.id(), two.id()};
        assertThat(admin("KEYS", "kaipay:sessions:*")).contains(sessions);
        jdbc.update("UPDATE demo_users SET enabled = FALSE WHERE id = ?", account.id());
        assertThat(one.get(secondPort, "/v1/auth/me").statusCode()).isEqualTo(401);
        assertThat(two.get(firstPort, "/v1/auth/me").statusCode()).isEqualTo(401);
        assertThat(admin("KEYS", "kaipay:sessions:*")).as("both sessions were deleted").doesNotContain(sessions);
    }

    @Test void aRequestInProgressCannotReviveASignedOutSession() throws Exception {
        var browser = signedIn(firstPort, security().provision("ADMIN", true));
        String session = browser.id();
        reviveAfterSignOut(firstSessions, browser);
        assertThat(admin("EXISTS", "kaipay:sessions:" + session).strip()).isEqualTo("0");
    }
    private <S extends Session> void reviveAfterSignOut(SessionRepository<S> sessions, Browser browser) throws Exception {
        S inProgress = sessions.findById(browser.id());
        assertThat(browser.post(secondPort, "/v1/auth/logout", "").statusCode()).isEqualTo(204);
        inProgress.setLastAccessedTime(java.time.Instant.now());
        assertThatCode(() -> sessions.save(inProgress)).doesNotThrowAnyException();
    }

    @Test void theSecondOfTwoSignInsOnOneSessionIsToldThatItFailed() throws Exception {
        var browser = new Browser();
        browser.token(firstPort);
        changeIdTwice(firstSessions, browser.id());
    }
    private static <S extends Session> void changeIdTwice(SessionRepository<S> sessions, String id) {
        S one = sessions.findById(id), two = sessions.findById(id);
        String lost = two.changeSessionId();
        one.changeSessionId();
        sessions.save(one);
        assertThatThrownBy(() -> sessions.save(two)).isInstanceOf(SharedStateUnavailableException.class);
        assertThat(sessions.findById(lost)).isNull();
        assertThat(sessions.findById(one.getId())).isNotNull();
    }

    @Test void whatALostRaceLeavesBehindIsNotASession() {
        admin("HSET", "kaipay:sessions:leftover", "lastAccessedTime", "x");
        assertThat(firstSessions.findById("leftover")).isNull();
        assertThat(admin("EXISTS", "kaipay:sessions:leftover").strip()).isEqualTo("0");
    }

    @Test void redisHoldsNoPasswordHashClassNameOrAddress() throws Exception {
        var account = security().provision("ADMIN", true);
        var browser = signedIn(firstPort, account);
        String stored = admin("HVALS", "kaipay:sessions:" + browser.id());
        assertThat(stored).contains(account.username(), "ADMIN")
                .doesNotContain(account.password(), "$2a$", "bcrypt", "java.", "org.springframework", "com.lky", browser.address);
    }

    @Test void theRedisUserCanDoNothingElse() {
        for (String[] command : new String[][]{{"KEYS", "*"}, {"FLUSHALL"}, {"CONFIG", "GET", "*"}, {"MONITOR"}, {"GET", "other"}, {"SET", "kaipay:x", "1"}}) {
            assertThat(redis("kaipay", PASSWORD, command)).as(String.join(" ", command)).contains("NOPERM");
        }
        assertThat(redis("default", "", "PING")).containsAnyOf("NOAUTH", "WRONGPASS");
    }

    // --- Limits ---

    @Test void tenSignInsAMinuteCountOnBothInstancesTogether() throws Exception {
        var account = security().provision("ADMIN", true);
        var browser = new Browser();
        for (int i = 0; i < 10; i++) {
            int port = i % 2 == 0 ? firstPort : secondPort;
            browser.token(port);
            assertThat(browser.signIn(port, new Account(account.id(), account.username(), "wrong")).statusCode()).isEqualTo(401);
        }
        for (int port : List.of(firstPort, secondPort)) {
            browser.token(port);
            var refused = browser.signIn(port, account);
            assertThat(refused.statusCode()).isEqualTo(429);
            assertThat(Integer.parseInt(refused.headers().firstValue("Retry-After").orElseThrow())).isBetween(1, 60);
        }
        assertThat(signedIn(firstPort, account)).as("another address has its own budget").isNotNull();
    }

    @Test void losingRedisAgainAndAgainAtMostDoublesALimitOfTwoInstances() throws Exception {
        var account = security().provision("ADMIN", true);
        var wrong = new Account(account.id(), account.username(), "wrong");
        var browser = new Browser();
        int admitted = 0;
        for (int i = 0; i < 40; i++) {
            if (i % 10 == 0) admin("FLUSHALL");
            int port = i % 2 == 0 ? firstPort : secondPort;
            browser.token(port);
            int status = browser.signIn(port, wrong).statusCode();
            assertThat(status).isIn(401, 429);
            if (status == 401) admitted++;
        }
        assertThat(admitted).as("each instance's own count holds").isEqualTo(20);
    }

    @Test void onlyTheProxyNamesTheClientAndMustNameExactlyOne() throws Exception {
        var account = security().provision("ADMIN", true);
        for (String address : new String[]{null, "unknown", "192.0.2.1, 192.0.2.2"}) {
            var browser = new Browser();
            browser.token(firstPort);
            browser.address = address;
            assertThat(browser.signIn(firstPort, account).statusCode()).as(address).isEqualTo(429);
        }
    }

    @Test void parallelAttemptsOnBothInstancesNeverExceedABudget() throws Exception {
        var secondLimits = second.getBean(SharedLimits.class);
        var budgets = List.of(new SharedLimits.Budget("test:total", 30), new SharedLimits.Budget("test:peer", 10));
        var attempts = new ArrayList<Callable<Duration>>();
        for (int i = 0; i < 50; i++) {
            var limits = i % 2 == 0 ? firstLimits : secondLimits;
            attempts.add(() -> limits.take(Duration.ofSeconds(30), budgets));
        }
        int taken = 0;
        try (var threads = Executors.newFixedThreadPool(50)) {
            for (var attempt : threads.invokeAll(attempts)) {
                Duration wait = attempt.get();
                if (wait.isZero()) taken++;
                else assertThat(wait).isBetween(Duration.ofMillis(1), Duration.ofSeconds(30));
            }
        }
        assertThat(taken).isEqualTo(10);
        assertThat(admin("GET", "kaipay:limit:test:total").strip()).as("a refused attempt takes nothing from the other budget").isEqualTo("10");
        assertThat(Long.parseLong(admin("PTTL", "kaipay:limit:test:peer").strip())).isBetween(1L, 30_000L);
    }

    @Test void aBudgetStartsAgainAfterItsWindow() {
        var budget = List.of(new SharedLimits.Budget("test:short", 1));
        assertThat(firstLimits.take(Duration.ofSeconds(1), budget)).isZero();
        assertThat(firstLimits.take(Duration.ofSeconds(1), budget)).isPositive();
        await().atMost(Duration.ofSeconds(3)).until(() -> firstLimits.take(Duration.ofSeconds(1), budget).isZero());
    }

    @Test void anApiKeyHasOneBudgetOnBothInstances() throws Exception {
        for (int i = 0; i < 30; i++) assertThat(machine(i % 2 == 0 ? firstPort : secondPort, "PUT").statusCode()).as("attempt " + i).isNotEqualTo(429);
        for (int port : List.of(firstPort, secondPort)) {
            var refused = machine(port, "PUT");
            assertThat(refused.statusCode()).isEqualTo(429);
            assertThat(refused.headers().firstValue("Retry-After")).contains("60");
        }
        assertThat(machine(firstPort, "GET").statusCode()).as("reading has its own budget").isEqualTo(404);
    }

    // --- Redis fails ---

    @Test void whileRedisIsDownBrowsersWaitAndApiKeysWork() throws Exception {
        var account = security().provision("ADMIN", true);
        var browser = signedIn(firstPort, account);
        stop();
        outage(browser);
        start();
        for (int port : List.of(firstPort, secondPort)) recovered(port);
        assertThat(browser.get(firstPort, "/v1/auth/me").statusCode()).as("sessions are in memory only").isEqualTo(401);
        assertThat(signedIn(secondPort, account).get(firstPort, "/v1/auth/me").statusCode()).isEqualTo(200);
    }

    @Test void aRedisThatDoesNotAnswerIsTheSameAndCostsHalfASecond() throws Exception {
        var browser = signedIn(firstPort, security().provision("ADMIN", true));
        pause();
        long started = System.nanoTime();
        assertThat(browser.get(firstPort, "/v1/auth/me").statusCode()).isEqualTo(503);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(1500));
        outage(browser);
        resume();
        recovered(firstPort);
        assertThat(browser.get(firstPort, "/v1/auth/me").statusCode()).as("the session survived").isEqualTo(200);
    }

    @Test void aPayerNeedsNoRedisAndLeavesTheSessionOfACookieAlone() throws Exception {
        UUID merchant = UUID.randomUUID(), customer = UUID.randomUUID();
        seed(merchant, customer);
        var account = security().provision("MERCHANT", true, merchant);
        var browser = signedIn(firstPort, account);
        String link = checkout(merchant, customer, account);
        assertThat(admin("EXPIRE", "kaipay:sessions:" + browser.id(), "60").strip()).isEqualTo("1");
        for (int port : List.of(firstPort, secondPort)) payer(browser, port, "GET", "", link, "READY");
        assertThat(secondsLeft(browser)).as("a payer does not keep a merchant signed in").isBetween(1L, 60L);

        stop();
        for (int port : List.of(firstPort, secondPort)) payer(browser, port, "GET", "", link, "READY");
        payer(browser, firstPort, "POST", "/pay", link, "PROCESSING");
        payer(browser, secondPort, "POST", "/pay", link, "PROCESSING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payments WHERE merchant_id = ?", Integer.class, merchant)).isEqualTo(1);
    }

    /** The link of a checkout, as the merchant's server gets it. */
    private String checkout(UUID merchant, UUID customer, Account account) {
        UUID integration = UUID.randomUUID();
        byte[] secret = sha256Bytes(UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII));
        jdbc.update("INSERT INTO merchant_integrations(id,merchant_id,customer_id,created_by,created_at) VALUES (?,?,?,?,now())", integration, merchant, customer, account.id());
        jdbc.update("INSERT INTO merchant_integration_keys(key_id,integration_id,secret_sha256,created_by,created_at) VALUES (?,?,?,?,now())",
                "m_" + integration.toString().replace("-", "").substring(0, 16), integration, sha256Bytes(new byte[32]), account.id());
        jdbc.update("INSERT INTO integration_checkouts(integration_id,client_reference,amount_cents,token_sha256,created_at,expires_at) VALUES (?,?,1500,?,now(),now() + interval '30 minutes')",
                integration, UUID.randomUUID(), sha256Bytes(secret));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }
    private void payer(Browser beside, int port, String method, String path, String link, String state) throws Exception {
        var response = CLIENT.send(beside.request(port, "/v1/checkout" + path).header("Authorization", "Bearer " + link)
                .method(method, BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(data(response).path("state").asText()).isEqualTo(state);
        assertThat(response.headers().firstValue("Set-Cookie")).isEmpty();
    }

    private void outage(Browser browser) throws Exception {
        for (int port : List.of(firstPort, secondPort)) {
            for (var response : List.of(browser.get(port, "/v1/auth/me"), browser.post(port, "/v1/auth/logout", ""), new Browser().get(port, "/v1/auth/csrf"))) {
                assertThat(response.statusCode()).isEqualTo(503);
                assertThat(mapper.readTree(response.body()).path("code").asText()).isEqualTo("TEMPORARILY_UNAVAILABLE");
                assertThat(response.headers().firstValue("Retry-After")).contains("5");
                assertThat(response.headers().firstValue("Set-Cookie")).as("the cookie stays").isEmpty();
                assertThat(response.headers().firstValue("X-Correlation-ID")).isPresent();
            }
            for (int i = 0; i < 5; i++) assertThat(machine(port, "GET").statusCode()).as("an unknown payment, not a refusal").isEqualTo(404);
        }
        String metrics = CLIENT.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                + second.getEnvironment().getProperty("local.management.port") + "/actuator/prometheus")).build(), HttpResponse.BodyHandlers.ofString()).body();
        assertThat(metrics).containsPattern("kaipay_shared_state_failures_total [1-9]");
    }

    @Test void whileRedisIsFullSignedInUsersContinueAndNobodyCanSignIn() throws Exception {
        var browser = signedIn(firstPort, security().provision("ADMIN", true));
        admin("CONFIG", "SET", "maxmemory", "1");
        for (int i = 0; i < 3; i++) assertThat(browser.get(firstPort, "/v1/auth/me").statusCode()).isEqualTo(200);
        assertThat(new Browser().get(firstPort, "/v1/auth/csrf").statusCode()).isEqualTo(503);
        assertThat(machine(firstPort, "GET").statusCode()).isEqualTo(404);
        admin("CONFIG", "SET", "maxmemory", "32mb");
        assertThat(new Browser().get(firstPort, "/v1/auth/csrf").statusCode()).isEqualTo(200);
    }

    @Test void theAnswerToACommittedPaymentArrivesEvenIfRedisStopsBeforeIt() throws Exception {
        UUID merchant = UUID.randomUUID(), customer = UUID.randomUUID();
        seed(merchant, customer);
        var browser = signedIn(firstPort, security().provision("MERCHANT", true, merchant));
        browser.merchant = merchant;
        Interruption.at(Moment.ANSWER, this::pause);
        var created = browser.pay(firstPort, customer, "answer-" + merchant);
        assertThat(Interruption.when).as("Redis stopped while the answer was written").isNull();
        assertThat(created.statusCode()).as(created.body()).isIn(200, 201, 202);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payments WHERE id = ?::uuid", Integer.class, data(created).path("id").asText())).isEqualTo(1);
    }

    @Test void aSignOutThatDidNotHappenLeavesTheCookie() throws Exception {
        var browser = signedIn(firstPort, security().provision("ADMIN", true));
        Interruption.at(Moment.SESSION_READ, this::pause);
        var refused = browser.post(firstPort, "/v1/auth/logout", "");
        assertThat(Interruption.when).as("Redis stopped after the session was read").isNull();
        assertThat(refused.statusCode()).isEqualTo(503);
        assertThat(refused.headers().firstValue("Set-Cookie")).isEmpty();
    }

    @Test void aSignInWhoseSessionWasNotStoredGivesNoCookie() throws Exception {
        var browser = new Browser();
        browser.token(firstPort);
        String before = browser.cookie;
        Interruption.at(Moment.PASSWORD_ACCEPTED, this::pause);
        var refused = browser.signIn(firstPort, security().provision("ADMIN", true));
        assertThat(Interruption.when).as("Redis stopped after the password was accepted").isNull();
        assertThat(refused.statusCode()).isEqualTo(503);
        assertThat(refused.headers().firstValue("Set-Cookie")).isEmpty();
        assertThat(browser.cookie).isEqualTo(before);
        resume();
        recovered(firstPort);
        assertThat(browser.get(firstPort, "/v1/auth/me").statusCode()).as("nobody is signed in").isEqualTo(401);
    }

    enum Moment { SESSION_READ, PASSWORD_ACCEPTED, ANSWER }

    /** Does something once, at one exact moment of the next request to instance A. */
    @TestConfiguration static class Interruption {
        private static volatile Moment when;
        private static Runnable action;
        private static void at(Moment moment, Runnable what) { action = what; when = moment; }
        private static void reached(Moment moment) { if (when == moment) { when = null; action.run(); } }

        /** Between Spring Session's filter and the security filters. */
        @Bean FilterRegistrationBean<Filter> sessionRead() {
            var registration = new FilterRegistrationBean<Filter>((request, response, chain) -> {
                if (when == Moment.SESSION_READ) ((HttpServletRequest) request).getSession(false);
                reached(Moment.SESSION_READ);
                chain.doFilter(request, response);
            });
            registration.setOrder(SessionRepositoryFilter.DEFAULT_ORDER + 1);
            return registration;
        }
        @EventListener void passwordAccepted(AuthenticationSuccessEvent event) { reached(Moment.PASSWORD_ACCEPTED); }
        @Bean Answer answer() { return new Answer(); }
    }
    /** After the controller has returned and its transaction is over, before the answer is written. */
    @ControllerAdvice static class Answer implements ResponseBodyAdvice<Object> {
        @Override public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converter) { return true; }
        @Override public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType type, Class<? extends HttpMessageConverter<?>> converter,
                                                ServerHttpRequest request, ServerHttpResponse response) {
            Interruption.reached(Moment.ANSWER);
            return body;
        }
    }

    // --- Clients ---

    private final class Browser {
        private String cookie, token, address = "198.51.100." + ++clients;
        private UUID merchant;

        private Browser copy() { var copy = new Browser(); copy.cookie = cookie; copy.token = token; return copy; }
        private String id() { return new String(Base64.getDecoder().decode(cookie.substring("JSESSIONID=".length())), StandardCharsets.US_ASCII); }
        private void token(int port) throws Exception {
            var response = get(port, "/v1/auth/csrf");
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            token = data(response).path("token").asText();
        }
        private HttpResponse<String> signIn(int port, Account account) throws Exception {
            return post(port, "/v1/auth/login", "username=" + account.username() + "&password=" + URLEncoder.encode(account.password(), StandardCharsets.UTF_8));
        }
        private HttpResponse<String> get(int port, String path) throws Exception { return send(request(port, path).GET()); }
        private HttpResponse<String> post(int port, String path, String form) throws Exception {
            return send(request(port, path).header("Content-Type", "application/x-www-form-urlencoded").POST(BodyPublishers.ofString(form)));
        }
        private HttpResponse<String> pay(int port, UUID customer, String key) throws Exception {
            return send(request(port, "/v1/payments").header("Content-Type", "application/json").header("Idempotency-Key", key)
                    .POST(BodyPublishers.ofString("{\"amountCents\":1500,\"currency\":\"MYR\",\"customerId\":\"" + customer + "\"}")));
        }
        private HttpRequest.Builder request(int port, String path) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(20));
            if (cookie != null) request.header("Cookie", cookie);
            if (token != null) request.header("X-CSRF-TOKEN", token);
            if (address != null) request.header("X-KaiPay-Client-Address", address);
            if (merchant != null) request.header("X-Merchant-Id", merchant.toString());
            return request;
        }
        private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
            var response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
            response.headers().firstValue("Set-Cookie").ifPresent(value -> cookie = value.split(";", 2)[0]);
            return response;
        }
    }

    private Browser signedIn(int port, Account account) throws Exception {
        var browser = new Browser();
        browser.token(port);
        assertThat(browser.signIn(port, account).statusCode()).isEqualTo(204);
        browser.token(port);
        return browser;
    }

    /** An unknown payment: the answer shows whether the key and its budget were accepted, and nothing is stored. */
    private HttpResponse<String> machine(int port, String method) throws Exception {
        String key = "Bearer kp_int_shared." + Base64.getUrlEncoder().withoutPadding().encodeToString(SECRET);
        return CLIENT.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/integrations/payments/" + UUID.randomUUID()))
                .header("Authorization", key).header("Content-Type", "application/json").header("X-KaiPay-Client-Address", "203.0.113.5")
                .method(method, "PUT".equals(method) ? BodyPublishers.ofString("{}") : BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode data(HttpResponse<String> response) throws Exception { return mapper.readTree(response.body()).path("data"); }

    // --- Redis ---

    private static void recovered(int port) {
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(200)).until(() -> CLIENT.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/v1/auth/csrf")).build(), HttpResponse.BodyHandlers.ofString()).statusCode() == 200);
    }
    /** KaiPay sets the expiry as a time of day, so the clock of a container that lags behind shows a little more. */
    private static long secondsLeft(Browser browser) { return Long.parseLong(admin("TTL", "kaipay:sessions:" + browser.id()).strip()); }
    private static String admin(String... command) { return redis("admin", ADMIN, command); }
    private static String redis(String user, String password, String... command) {
        var line = new ArrayList<>(List.of("redis-cli", "--no-auth-warning"));
        if (!password.isEmpty()) line.addAll(List.of("--user", user, "--pass", password));
        line.addAll(List.of(command));
        try {
            var result = REDIS.execInContainer(line.toArray(String[]::new));
            return result.getStdout() + result.getStderr();
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }
    private void pause() { REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec(); }
    private void resume() { REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec(); }
    private void stop() { REDIS.getDockerClient().stopContainerCmd(REDIS.getContainerId()).withTimeout(5).exec(); }
    private void start() {
        REDIS.getDockerClient().startContainerCmd(REDIS.getContainerId()).exec();
        await().atMost(Duration.ofSeconds(10)).ignoreExceptions().until(() -> admin("PING").contains("PONG"));
    }

    private static int freePort() {
        // Below the ports that Linux and Windows give to connections, because Redis binds it only later.
        for (int attempt = 0; ; attempt++) {
            int port = java.util.concurrent.ThreadLocalRandom.current().nextInt(20000, 24000);
            try (var socket = new ServerSocket(port)) { return socket.getLocalPort(); }
            catch (java.io.IOException inUse) { if (attempt == 50) throw new AssertionError(inUse); }
        }
    }
    private static String sha256(byte[] value) { return HexFormat.of().formatHex(sha256Bytes(value)); }
    private static byte[] sha256Bytes(byte[] value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
