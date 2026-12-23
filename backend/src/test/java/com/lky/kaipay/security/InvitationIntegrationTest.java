package com.lky.kaipay.security;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.AppenderBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lky.kaipay.AbstractPostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** Invitations through real sessions, CSRF tokens and routes, with every log line of the application captured. */
class InvitationIntegrationTest extends AbstractPostgresIntegrationTest {
    static final String ADMIN = "/v1/admin/invitations";
    static final String ACCEPT = "/v1/auth/accept-invitation";
    static final String FORM = "application/x-www-form-urlencoded;charset=UTF-8";
    static final String PASSWORD = "chosen-by-the-person-1";

    @Autowired private TestRestTemplate http;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper mapper;

    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    private final List<String> logs = new CopyOnWriteArrayList<>();
    private final AppenderBase<ILoggingEvent> capture = new AppenderBase<>() {
        @Override protected void append(ILoggingEvent event) {
            logs.add(event.getFormattedMessage() + (event.getThrowableProxy() == null ? ""
                    : ThrowableProxyUtil.asString(event.getThrowableProxy())));
        }
    };
    private SecurityHttpFixtures.Account admin;
    private HttpHeaders adminHeaders;

    @BeforeEach void signIn() {
        capture.start();
        root.addAppender(capture);
        admin = security().provision("ADMIN", true);
        adminHeaders = security().login(admin).headers();
    }

    @AfterEach void stopCapture() {
        root.detachAppender(capture);
        capture.stop();
    }

    @Test void anInvitedPersonSetsTheirOwnPasswordThenSignsInWithoutAMerchantAndCanApply() throws Exception {
        var created = invite("new.merchant");
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        assertThat(created.getHeaders().getCacheControl()).contains("no-store");
        JsonNode body = data(created);
        String code = body.path("setupCode").asText();
        assertThat(code).matches("[0-9a-f]{4}(-[0-9a-f]{4}){7}");
        JsonNode invitation = body.path("invitation");
        assertThat(fields(invitation)).containsExactly("invitationId", "username", "status", "invitedBy", "createdAt",
                "expiresAt", "closedAt", "cancelledBy", "userId");
        assertThat(invitation.path("status").asText()).isEqualTo("OPEN");
        assertThat(invitation.path("invitedBy").path("userId").asText()).isEqualTo(admin.id().toString());
        assertThat(jdbc.queryForObject("SELECT expires_at - created_at = interval '24 hours' FROM merchant_user_invitations",
                Boolean.class)).isTrue();

        // Spaces, hyphens and capitals don't matter when the code is typed.
        var browser = anonymous();
        String typed = code.toUpperCase().replace("-", " ");
        var accepted = send(browser, FORM, form("username", "new.merchant", "code", typed, "password", PASSWORD), "");
        assertThat(accepted.getStatusCode().value()).as(accepted.getBody()).isEqualTo(204);
        assertThat(http.exchange("/v1/auth/me", HttpMethod.GET, new HttpEntity<>(browser.headers()), String.class)
                .getStatusCode().value()).as("accepting does not sign in").isEqualTo(401);

        var user = jdbc.queryForMap("SELECT id, role, enabled, credential_version FROM demo_users WHERE username = 'new.merchant'");
        assertThat(user).containsEntry("role", "MERCHANT").containsEntry("enabled", true).containsEntry("credential_version", 0L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM demo_merchant_memberships WHERE user_id = ?", Long.class, user.get("id"))).isZero();

        var signedIn = security().login(new SecurityHttpFixtures.Account((UUID) user.get("id"), "new.merchant", PASSWORD));
        JsonNode me = data(http.exchange("/v1/auth/me", HttpMethod.GET, new HttpEntity<>(signedIn.headers()), String.class));
        assertThat(me.path("roles").toString()).isEqualTo("[\"MERCHANT\"]");
        assertThat(me.path("merchants")).isEmpty();

        var application = http.exchange("/v1/onboarding/applications", HttpMethod.POST, new HttpEntity<>(Map.of("details", Map.of(
                "legalName", "Invited test Kedai", "businessType", "RETAIL", "registrationNumber", "SIM-12345678",
                "contactEmail", "owner@invited.example", "description", "Made-up shop"), "detailsSynthetic", true,
                "detailsComplete", true), json(signedIn.headers())), String.class);
        assertThat(application.getStatusCode().value()).as(application.getBody()).isEqualTo(201);
        String applicationId = data(application).path("applicationId").asText();
        JsonNode review = data(http.exchange("/v1/admin/onboarding/applications/" + applicationId, HttpMethod.GET,
                new HttpEntity<>(adminHeaders), String.class));
        assertThat(review.path("applicantInvitedBy").path("userId").asText()).isEqualTo(admin.id().toString());
        assertThat(review.path("applicantInvitedBy").path("username").asText()).isEqualTo(admin.username());

        JsonNode listed = data(list(adminHeaders)).path("content").get(0);
        assertThat(listed.path("status").asText()).isEqualTo("ACCEPTED");
        assertThat(listed.path("userId").asText()).isEqualTo(user.get("id").toString());
        assertThat(listed.path("closedAt").isNull()).isFalse();
        assertThat(logs).anyMatch(line -> line.contains("event=INVITATION_ACCEPTED"));
    }

    @Test void theCodeAndPasswordAreNeitherStoredNorLoggedNorShownAgain() {
        String code = code(invite("quiet.person"));
        String digits = code.replace("-", "");
        String wrong = (digits.charAt(0) == '0' ? "1" : "0") + digits.substring(1);
        assertThat(accept("quiet.person", wrong, PASSWORD).getStatusCode().value()).isEqualTo(422);
        assertThat(accept("quiet.person", code, "short").getStatusCode().value()).isEqualTo(400);
        assertThat(accept("quiet.person", code, PASSWORD).getStatusCode().value()).isEqualTo(204);

        String stored = jdbc.queryForObject("SELECT string_agg(to_jsonb(i)::text, '') FROM merchant_user_invitations i", String.class)
                + jdbc.queryForObject("SELECT string_agg(to_jsonb(u)::text, '') FROM demo_users u", String.class);
        String shown = list(adminHeaders).getBody();
        for (String secret : List.of(digits, code, PASSWORD)) {
            assertThat(stored).doesNotContain(secret);
            assertThat(shown).doesNotContain(secret);
            assertThat(logs).noneMatch(line -> line.contains(secret));
        }
        assertThat(logs).noneMatch(line -> line.contains("quiet.person") && line.contains("Security event"));
        assertThat(logs).anyMatch(line -> line.contains("event=INVITATION_REFUSED"));
    }

    @Test void everyMismatchGetsTheSameAnswer() {
        String code = code(invite("same.answer"));
        String used = code(invite("used.one"));
        assertThat(accept("used.one", used, PASSWORD).getStatusCode().value()).isEqualTo(204);
        String cancelled = code(invite("cancelled.one"));
        assertThat(cancel(invitationId("cancelled.one"), adminHeaders).getStatusCode().value()).isEqualTo(200);
        String expired = insertInvitation("expired.one", "now() - interval '2 days'", "now() - interval '1 day'");
        String other = MerchantUserInvitations.format(new byte[16]);

        var answers = new ArrayList<JsonNode>();
        for (var attempt : List.of(List.of("someone.else", code), List.of("same.answer", other), List.of("same.answer", "not-a-code"),
                List.of("Same.Answer", code), List.of("used.one", used), List.of("cancelled.one", cancelled),
                List.of("expired.one", expired), List.of("no", code))) {
            var response = accept(attempt.get(0), attempt.get(1), PASSWORD);
            assertThat(response.getStatusCode().value()).as(attempt.toString()).isEqualTo(422);
            ObjectNode answer = (ObjectNode) read(response);
            answer.remove("timestamp");
            answers.add(answer);
        }
        assertThat(answers).allSatisfy(answer -> assertThat(answer).isEqualTo(answers.get(0)));
        assertThat(answers.get(0).path("code").asText()).isEqualTo("INVITATION_REFUSED");
        assertThat(answers.get(0).path("message").asText()).isEqualTo(MerchantUserInvitations.REFUSED);
        assertThat(count("demo_users WHERE username IN ('same.answer', 'someone.else', 'cancelled.one', 'expired.one')")).isZero();
        assertThat(accept("same.answer", code, PASSWORD).getStatusCode().value()).as("still usable").isEqualTo(204);
    }

    @Test void aWeakPasswordDoesNotUseTheCodeUp() {
        String code = code(invite("weak.first"));
        for (String password : List.of("eleven-char", "x".repeat(73), "twelve-chars\0x", "ü".repeat(37))) {
            var response = accept("weak.first", code, password);
            assertThat(response.getStatusCode().value()).isEqualTo(400);
            assertThat(read(response).path("code").asText()).isEqualTo("PASSWORD_NOT_ACCEPTED");
            assertThat(read(response).path("message").asText()).contains("at least 12 characters");
        }
        assertThat(accept("weak.first", code, "ü".repeat(36)).getStatusCode().value()).as("72 bytes is enough").isEqualTo(204);
    }

    @Test void onlyAdministratorsInviteListAndCancelAndAcceptingNeedsCsrf() {
        String code = code(invite("guarded.one"));
        UUID invitation = invitationId("guarded.one");
        var anonymous = anonymous().headers();
        var merchant = security().login(security().provision("MERCHANT", true)).headers();
        for (var headers : List.of(anonymous, merchant)) {
            int expected = headers == anonymous ? 401 : 403;
            assertThat(list(headers).getStatusCode().value()).isEqualTo(expected);
            assertThat(invite(Map.of("username", "sneaky.one"), headers).getStatusCode().value()).isEqualTo(expected);
            assertThat(cancel(invitation, headers).getStatusCode().value()).isEqualTo(expected);
        }
        assertThat(count("merchant_user_invitations WHERE username = 'sneaky.one'")).isZero();

        var noToken = anonymous();
        noToken.token = null;
        var refused = send(noToken, FORM, form("username", "guarded.one", "code", code, "password", PASSWORD), "");
        assertThat(refused.getStatusCode().value()).isEqualTo(401);
        assertThat(count("demo_users WHERE username = 'guarded.one'")).isZero();
        assertThat(accept("guarded.one", code, PASSWORD).getStatusCode().value()).isEqualTo(204);
    }

    /** The route is open to anyone with a CSRF token. A signed-in caller makes an account but keeps their own session. */
    @Test void aSignedInCallerCanAcceptAndStaysWhoTheyWere() throws Exception {
        String forAdmin = code(invite("made.by.admin"));
        String forMerchant = code(invite("made.by.merchant"));
        var merchant = security().provision("MERCHANT", true);
        HttpHeaders merchantHeaders = security().login(merchant).headers();
        for (var caller : List.of(Map.entry(adminHeaders, admin.username()), Map.entry(merchantHeaders, merchant.username()))) {
            boolean byAdmin = caller.getKey() == adminHeaders;
            String username = byAdmin ? "made.by.admin" : "made.by.merchant";
            HttpHeaders headers = new HttpHeaders();
            headers.putAll(caller.getKey());
            headers.set(HttpHeaders.CONTENT_TYPE, FORM);
            var accepted = http.exchange(ACCEPT, HttpMethod.POST, new HttpEntity<>(form("username", username, "code",
                    byAdmin ? forAdmin : forMerchant, "password", PASSWORD), headers), String.class);
            assertThat(accepted.getStatusCode().value()).as(username).isEqualTo(204);
            assertThat(accepted.getHeaders().get(HttpHeaders.SET_COOKIE)).as("the session is not replaced").isNull();
            var me = http.exchange("/v1/auth/me", HttpMethod.GET, new HttpEntity<>(caller.getKey()), String.class);
            assertThat(data(me).path("username").asText()).isEqualTo(caller.getValue());
        }
        assertThat(jdbc.queryForList("SELECT role FROM demo_users WHERE username LIKE 'made.by.%'", String.class))
                .containsExactly("MERCHANT", "MERCHANT");
    }

    @Test void noRequestCanChooseTheRole() {
        var created = invite(Map.of("username", "role.free", "role", "ADMIN"), adminHeaders);
        String code = code(created);
        var extra = send(anonymous(), FORM, form("username", "role.free", "code", code, "password", PASSWORD, "role", "ADMIN"), "");
        assertThat(extra.getStatusCode().value()).isEqualTo(400);
        assertThat(count("demo_users WHERE username = 'role.free'")).isZero();
        assertThat(accept("role.free", code, PASSWORD).getStatusCode().value()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT role FROM demo_users WHERE username = 'role.free'", String.class)).isEqualTo("MERCHANT");
    }

    /** The filter before CSRF answers every malformed request itself, with or without a token. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void malformedAcceptRequestsGetA4xxNeverA500(boolean withToken) {
        String code = code(invite("format.check"));
        String good = form("username", "format.check", "code", code, "password", PASSWORD);
        String boundary = "kp-boundary";
        String address = "Send the fields in the request body, not in the address";
        String type = "Send the fields as a URL-encoded form";
        String unreadable = "The form could not be read";
        String once = "Send username, code and password once each, and nothing else";
        record Case(String name, String contentType, String body, String query, int status, String message) {}
        var cases = List.of(
                new Case("query string", FORM, good, "?code=" + code, 400, address),
                new Case("fields only in the query", FORM, "", "?" + good, 400, address),
                new Case("JSON", MediaType.APPLICATION_JSON_VALUE, "{\"username\":\"format.check\",\"code\":\"" + code
                        + "\",\"password\":\"" + PASSWORD + "\"}", "", 415, type),
                new Case("multipart", "multipart/form-data; boundary=" + boundary, "--" + boundary
                        + "\r\nContent-Disposition: form-data; name=\"username\"\r\n\r\nformat.check\r\n--" + boundary + "--\r\n", "", 415, type),
                new Case("malformed multipart", "multipart/form-data; boundary=" + boundary, "--" + boundary + "\r\ngarbage", "", 415, type),
                new Case("plain text", MediaType.TEXT_PLAIN_VALUE, good, "", 415, type),
                new Case("malformed content type", "application/", good, "", 415, type),
                // Only too large: every field once, so nothing but the 8 KB form limit can refuse it.
                new Case("oversized", FORM, form("username", "format.check", "code", code, "password", "p".repeat(9000)), "", 400, unreadable),
                new Case("badly encoded", FORM, "username=format.check&code=%zz&password=" + PASSWORD, "", 400, unreadable),
                new Case("missing field", FORM, form("username", "format.check", "code", code), "", 400, "username, code and password are required"),
                new Case("repeated field", FORM, good + "&username=format.check", "", 400, once),
                new Case("unknown field", FORM, good + "&role=ADMIN", "", 400, once));
        for (var check : cases) {
            var browser = anonymous();
            if (!withToken) browser.token = null;
            var response = send(browser, check.contentType(), check.body(), check.query());
            assertThat(response.getStatusCode().value()).as(check.name() + ": " + response.getBody()).isEqualTo(check.status());
            assertThat(read(response).path("code").asText()).as(check.name())
                    .isEqualTo(check.status() == 415 ? "UNSUPPORTED_FORM_TYPE" : "INVALID_FORM");
            assertThat(read(response).path("message").asText()).as(check.name()).isEqualTo(check.message());
            assertThat(response.getBody()).as(check.name()).doesNotContain(code, PASSWORD);
            assertThat(response.getHeaders().getCacheControl()).as(check.name()).contains("no-store");
        }
        assertThat(count("demo_users WHERE username = 'format.check'")).isZero();
        assertThat(logs).noneMatch(line -> line.contains("Unhandled request failure"));
        assertThat(accept("format.check", code, PASSWORD).getStatusCode().value()).as("the code still works").isEqualTo(204);
    }

    @Test void usernamesFollowTheRulesAndNeverMatchAnAccountInAnyCase() {
        for (String username : List.of("Capital.one", "with@sign", "ab", "x".repeat(51), "space name", "")) {
            assertThat(invite(username).getStatusCode().value()).as(username).isEqualTo(400);
        }
        jdbc.update("INSERT INTO demo_users (id, username, password_hash, role) VALUES (?, 'Taken.Name', 'synthetic-hash-fixture', 'MERCHANT')",
                UUID.randomUUID());
        assertThat(read(invite("taken.name")).path("message").asText()).isEqualTo("An account named taken.name already exists");
        assertThat(invite("taken.name").getStatusCode().value()).isEqualTo(409);
        assertThat(count("merchant_user_invitations")).as("the refused invite was rolled back").isZero();
    }

    @Test void oneOpenInvitationPerUsernameUntilItIsCancelledOrExpires() {
        String first = code(invite("again.one"));
        assertThat(invite("again.one").getStatusCode().value()).isEqualTo(409);

        UUID id = invitationId("again.one");
        JsonNode cancelled = data(cancel(id, adminHeaders));
        assertThat(cancelled.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(cancelled.path("cancelledBy").path("userId").asText()).isEqualTo(admin.id().toString());
        assertThat(cancel(id, adminHeaders).getStatusCode().value()).isEqualTo(409);
        assertThat(cancel(UUID.randomUUID(), adminHeaders).getStatusCode().value()).isEqualTo(404);
        assertThat(accept("again.one", first, PASSWORD).getStatusCode().value()).isEqualTo(422);

        String second = code(invite("again.one"));
        assertThat(second).isNotEqualTo(first);

        insertInvitation("late.one", "now() - interval '2 days'", "now() - interval '1 day'");
        UUID late = invitationId("late.one");
        assertThat(data(list(adminHeaders)).path("content").findValuesAsText("status")).contains("EXPIRED");
        assertThat(cancel(late, adminHeaders).getStatusCode().value()).as("expired cannot be cancelled").isEqualTo(409);
        assertThat(invite("late.one").getStatusCode().value()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT status FROM merchant_user_invitations WHERE id = ?", String.class, late)).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("SELECT closed_at >= expires_at FROM merchant_user_invitations WHERE id = ?", Boolean.class, late)).isTrue();
        assertThat(accept("again.one", second, PASSWORD).getStatusCode().value()).isEqualTo(204);
    }

    @Test void anAccountMadeMeanwhileByTheOperatorLeavesTheInvitationOpen() {
        String code = code(invite("operator.first"));
        jdbc.update("INSERT INTO demo_users (id, username, password_hash, role) VALUES (?, 'Operator.First', 'synthetic-hash-fixture', 'MERCHANT')",
                UUID.randomUUID());
        var response = accept("operator.first", code, PASSWORD);
        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(read(response).path("message").asText()).contains("no longer available");
        assertThat(count("demo_users WHERE username = 'operator.first'")).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM merchant_user_invitations", String.class)).isEqualTo("OPEN");
    }

    @Test void theListIsPagedAndRefusesUnknownParameters() {
        for (int i = 0; i < 3; i++) code(invite("paged.user" + i));
        JsonNode page = data(http.exchange(ADMIN + "?page=1&size=2", HttpMethod.GET, new HttpEntity<>(adminHeaders), String.class));
        assertThat(page.path("content")).hasSize(1);
        assertThat(page.path("content").get(0).path("username").asText()).isEqualTo("paged.user0");
        for (String query : List.of("?status=OPEN", "?page=", "?size=101", "?page=101")) {
            assertThat(http.exchange(ADMIN + query, HttpMethod.GET, new HttpEntity<>(adminHeaders), String.class)
                    .getStatusCode().value()).as(query).isEqualTo(400);
        }
    }

    private ResponseEntity<String> invite(String username) {
        return invite(Map.of("username", username), adminHeaders);
    }

    private ResponseEntity<String> invite(Object body, HttpHeaders headers) {
        return http.exchange(ADMIN, HttpMethod.POST, new HttpEntity<>(body, json(headers)), String.class);
    }

    private ResponseEntity<String> list(HttpHeaders headers) {
        return http.exchange(ADMIN, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private ResponseEntity<String> cancel(UUID invitation, HttpHeaders headers) {
        return http.exchange(ADMIN + "/" + invitation + "/cancel", HttpMethod.POST, new HttpEntity<>(headers), String.class);
    }

    ResponseEntity<String> accept(String username, String code, String password) {
        return send(anonymous(), FORM, form("username", username, "code", code, "password", password), "");
    }

    private ResponseEntity<String> send(SecurityHttpFixtures.Browser browser, String contentType, String body, String query) {
        HttpHeaders headers = browser.headers();
        headers.set(HttpHeaders.CONTENT_TYPE, contentType);
        var response = parses(contentType)
                ? http.exchange(ACCEPT + query, HttpMethod.POST, new HttpEntity<>(body, headers), String.class)
                : sendRaw(headers, body, query);
        browser.acceptCookies(response);
        return response;
    }

    private static boolean parses(String contentType) {
        try {
            MediaType.parseMediaType(contentType);
            return true;
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    /** Spring's client will not send a Content-Type it cannot parse; the JDK client sends it as written. */
    private ResponseEntity<String> sendRaw(HttpHeaders headers, String body, String query) {
        var request = HttpRequest.newBuilder(URI.create(http.getRootUri() + ACCEPT + query)).version(HttpClient.Version.HTTP_1_1)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        headers.forEach((name, values) -> values.forEach(value -> request.header(name, value)));
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            HttpHeaders answer = new HttpHeaders();
            response.headers().map().forEach(answer::addAll);
            return new ResponseEntity<>(response.body(), answer, response.statusCode());
        } catch (IOException | InterruptedException failure) {
            throw new AssertionError(failure);
        }
    }

    private SecurityHttpFixtures.Browser anonymous() {
        var browser = new SecurityHttpFixtures.Browser();
        security().refresh(browser);
        return browser;
    }

    private String code(ResponseEntity<String> created) {
        assertThat(created.getStatusCode().value()).as(created.getBody()).isEqualTo(201);
        return data(created).path("setupCode").asText();
    }

    private UUID invitationId(String username) {
        return jdbc.queryForObject("SELECT id FROM merchant_user_invitations WHERE username = ? ORDER BY created_at DESC LIMIT 1",
                UUID.class, username);
    }

    /** An open invitation with chosen times, which the service would never write; returns its code. */
    private String insertInvitation(String username, String createdAt, String expiresAt) {
        byte[] raw = new byte[16];
        new SecureRandom().nextBytes(raw);
        String code = MerchantUserInvitations.format(raw);
        jdbc.update("INSERT INTO merchant_user_invitations (id, username, code_hash, status, invited_by, created_at, expires_at) "
                + "VALUES (?, ?, ?, 'OPEN', ?, " + createdAt + ", " + expiresAt + ")", UUID.randomUUID(), username,
                MerchantUserInvitations.codeHash(code), admin.id());
        return code;
    }

    private long count(String fromWhere) {
        return jdbc.queryForObject("SELECT count(*) FROM " + fromWhere, Long.class);
    }

    private static HttpHeaders json(HttpHeaders headers) {
        HttpHeaders copy = new HttpHeaders();
        copy.putAll(headers);
        copy.setContentType(MediaType.APPLICATION_JSON);
        return copy;
    }

    static String form(String... pairs) {
        var parts = new ArrayList<String>();
        for (int i = 0; i < pairs.length; i += 2) {
            parts.add(pairs[i] + "=" + URLEncoder.encode(pairs[i + 1], StandardCharsets.UTF_8));
        }
        return String.join("&", parts);
    }

    private JsonNode read(ResponseEntity<String> response) {
        try {
            return mapper.readTree(response.getBody());
        } catch (Exception unreadable) {
            throw new AssertionError(unreadable);
        }
    }

    private JsonNode data(ResponseEntity<String> response) {
        assertThat(response.getStatusCode().is2xxSuccessful()).as(response.getBody()).isTrue();
        return read(response).path("data");
    }

    private static List<String> fields(JsonNode node) {
        var names = new ArrayList<String>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
