package com.lky.kaipay.onboarding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.AbstractPostgresIntegrationTest;
import com.lky.kaipay.security.SecurityHttpFixtures.Account;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Applications driven through real sessions, CSRF tokens and routes. One applicant and two administrators are signed in. */
abstract class AbstractOnboardingIntegrationTest extends AbstractPostgresIntegrationTest {

    protected static final String OWN = "/v1/onboarding/applications";
    protected static final String ADMIN = "/v1/admin/onboarding/applications";
    protected static final String NAME = "Onboarding test Kedai Kopi";
    /** Registration numbers by the result of their simulated registry check. */
    protected static final String MATCHING = "SIM-12345678";
    protected static final String NOT_FOUND = "SIM-40400000";
    protected static final String NAME_MISMATCH = "SIM-40900000";

    @Autowired protected TestRestTemplate http;
    @Autowired protected ObjectMapper mapper;
    @Autowired protected JdbcTemplate jdbc;

    protected User applicant;
    protected User firstAdmin;
    protected User secondAdmin;

    /** A signed-in browser session. */
    protected record User(Account account, HttpHeaders headers) {
        UUID id() {
            return account.id();
        }
    }

    /** The application and the version that a user last saw. */
    protected record Seen(UUID id, int version) {
    }

    @BeforeEach
    void signIn() {
        applicant = user("MERCHANT");
        firstAdmin = user("ADMIN");
        secondAdmin = user("ADMIN");
    }

    @AfterEach
    void deleteApplicationsAndTheirMerchants() {
        List<UUID> merchants = jdbc.queryForList("SELECT merchant_id FROM merchant_applications WHERE merchant_id IS NOT NULL", UUID.class);
        jdbc.update("DELETE FROM merchant_application_events");
        jdbc.update("DELETE FROM merchant_applications");
        merchants.forEach(this::deleteMerchant);
    }

    protected void deleteMerchant(UUID merchant) {
        jdbc.update("DELETE FROM payment_events_outbox WHERE aggregate_id IN (SELECT id::text FROM payments WHERE merchant_id = ?)", merchant);
        for (String table : List.of("merchant_status_events", "idempotency_records", "payments", "customers")) {
            jdbc.update("DELETE FROM " + table + " WHERE merchant_id = ?", merchant);
        }
        jdbc.update("DELETE FROM merchants WHERE id = ?", merchant);
    }

    protected User user(String role, UUID... merchants) {
        Account account = security().provision(role, true, merchants);
        return new User(account, security().login(account).headers());
    }

    protected ResponseEntity<String> call(HttpMethod method, String path, Object body, User user) {
        return http.exchange(path, method, new HttpEntity<>(body, user.headers()), String.class);
    }

    protected ResponseEntity<String> get(String path, User user) {
        return call(HttpMethod.GET, path, null, user);
    }

    protected ResponseEntity<String> post(String path, Object body, User user) {
        return call(HttpMethod.POST, path, body, user);
    }

    protected ResponseEntity<String> pay(User user, String merchant, String customer) {
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(user.headers());
        headers.set("X-Merchant-Id", merchant);
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        return post("/v1/payments", Map.of("amountCents", 1_000, "currency", "MYR", "customerId", customer), new User(user.account(), headers));
    }

    protected JsonNode json(ResponseEntity<String> response) {
        try {
            return mapper.readTree(response.getBody());
        } catch (Exception unreadable) {
            throw new AssertionError(unreadable);
        }
    }

    protected JsonNode data(ResponseEntity<String> response) {
        assertThat(response.getStatusCode().is2xxSuccessful()).as(response.getBody()).isTrue();
        return json(response).path("data");
    }

    /** Asserts the status and returns the message. */
    protected String refusal(ResponseEntity<String> response, int status) {
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(status);
        return json(response).path("message").asText();
    }

    protected static Map<String, Object> details(String registrationNumber) {
        return new HashMap<>(Map.of("legalName", NAME, "businessType", "FOOD_AND_BEVERAGE", "registrationNumber", registrationNumber,
                "contactEmail", "owner@kedai-kopi.example", "website", "https://kedai-kopi.example/menu", "description", "Coffee and toast"));
    }

    protected static Map<String, Object> submission(Map<String, Object> details) {
        return new HashMap<>(Map.of("details", details, "detailsSynthetic", true, "detailsComplete", true));
    }

    protected Seen seen(ResponseEntity<String> response) {
        JsonNode data = data(response);
        return new Seen(UUID.fromString(data.path("applicationId").asText()), data.path("version").asInt());
    }

    protected Seen submit(User user, String registrationNumber) {
        return seen(post(OWN, submission(details(registrationNumber)), user));
    }

    protected ResponseEntity<String> resubmit(Seen application, String registrationNumber, User user) {
        var body = submission(details(registrationNumber));
        body.put("version", application.version());
        return post(OWN + "/" + application.id() + "/resubmit", body, user);
    }

    protected ResponseEntity<String> withdraw(Seen application, User user) {
        return post(OWN + "/" + application.id() + "/withdraw", Map.of("version", application.version()), user);
    }

    /** action is the last part of an administrator route; reason may be null. */
    protected ResponseEntity<String> decide(String action, Seen application, String reason, User admin) {
        var body = new HashMap<String, Object>(Map.of("version", application.version()));
        if (reason != null) {
            body.put("reasonCode", reason);
        }
        return post(ADMIN + "/" + application.id() + "/" + action, body, admin);
    }

    /** Submitted by the user, then reviewed and recommended by the first administrator. */
    protected Seen recommended(User user, String registrationNumber) {
        return reviewed(submit(user, registrationNumber), firstAdmin);
    }

    protected Seen reviewed(Seen submitted, User admin) {
        return seen(decide("recommend", seen(decide("start-review", submitted, null, admin)), null, admin));
    }

    /** The stored application and a count of everything an approval would add, to show that nothing changed. */
    protected List<Object> stored(UUID application) {
        return List.of(jdbc.queryForMap("SELECT * FROM merchant_applications WHERE id = ?", application).toString(),
                history(application), count("merchants"), count("customers"), count("merchant_status_events"),
                count("demo_merchant_memberships"));
    }

    protected long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    /** Oldest first, as "version from>to reason registry-check actor". */
    protected List<String> history(UUID application) {
        return jdbc.query("SELECT * FROM merchant_application_events WHERE application_id = ? ORDER BY version", (row, index) ->
                String.join(" ", row.getString("version"), row.getString("from_status") + ">" + row.getString("to_status"),
                        String.valueOf(row.getString("reason_code")), String.valueOf(row.getString("registry_check")),
                        row.getString("actor_user_id")), application);
    }

    protected String status(UUID application) {
        return jdbc.queryForObject("SELECT status FROM merchant_applications WHERE id = ?", String.class, application);
    }
}
