package com.lky.kaipay.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.AbstractPostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Signing in and accepting an invitation use up one budget per peer. Like a refused sign-in, a 429 ends the session it
 * came with, and no other refusal does. The password is hashed only after the code matched.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "kaipay.security.login.peer-attempts=4", "kaipay.security.login.total-attempts=12"})
@DirtiesContext
class InvitationAdmissionIntegrationTest extends AbstractPostgresIntegrationTest {
    @Autowired private TestRestTemplate http;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper mapper;
    @MockitoSpyBean private PasswordEncoder encoder;
    private static final String PASSWORD = "chosen-by-the-person-1";

    @Test void acceptingAndSigningInShareOneBudget() throws Exception {
        // Observe the original 429: an optional Apache client would honour Retry-After and retry.
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.SimpleClientHttpRequestFactory());
        var admin = security().provision("ADMIN", true);
        HttpHeaders headers = security().login(admin).headers(); // first attempt
        headers.setContentType(MediaType.APPLICATION_JSON);
        String code = invite("budget.user", headers);
        String other = invite("hashed.user", headers);

        // A malformed request is refused before the limiter and costs nothing.
        var person = fresh();
        assertThat(accept(person, "budget.user", code, "x", "?code=" + code).getStatusCode().value()).isEqualTo(400);
        String session = person.cookie;
        assertThat(accept(person, "budget.user", other, PASSWORD, "").getStatusCode().value()).isEqualTo(422); // second
        // Sign-in hashes a fixed dummy value itself; only the submitted password counts here.
        verify(encoder, never()).encode(PASSWORD);
        security().refresh(person);
        assertThat(person.cookie).as("a refused acceptance keeps the session").isEqualTo(session);
        assertThat(accept(fresh(), "hashed.user", other, PASSWORD, "").getStatusCode().value()).isEqualTo(204); // third
        verify(encoder, times(1)).encode(PASSWORD);
        var browser = fresh();
        assertThat(security().loginResponse("budget.user", "incorrect-password", browser).getStatusCode().value()).isEqualTo(401); // fourth

        var blocked = accept(person, "budget.user", code, PASSWORD, "");
        assertThat(blocked.getStatusCode().value()).isEqualTo(429);
        assertThat(blocked.getHeaders().getFirst("Retry-After")).matches("[1-6][0-9]?");
        assertThat(blocked.getHeaders().getCacheControl()).contains("no-store");
        assertThat(mapper.readTree(blocked.getBody()).path("message").asText()).isEqualTo("Temporarily unavailable; try again later");
        assertThat(blocked.getBody()).doesNotContain(code, "budget.user");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM demo_users WHERE username = 'budget.user'", Long.class)).isZero();
        verify(encoder, times(1)).encode(PASSWORD);
        security().refresh(person);
        assertThat(person.cookie).as("a 429 ends the session it came with").isNotEqualTo(session);
        security().refresh(browser);
        assertThat(security().loginResponse(admin.username(), admin.password(), browser).getStatusCode().value()).isEqualTo(429);
    }

    private String invite(String username, HttpHeaders headers) throws Exception {
        var created = http.exchange(InvitationIntegrationTest.ADMIN, HttpMethod.POST, new HttpEntity<>(Map.of("username", username), headers),
                String.class);
        assertThat(created.getStatusCode().value()).as(created.getBody()).isEqualTo(201);
        return mapper.readTree(created.getBody()).path("data").path("setupCode").asText();
    }

    private SecurityHttpFixtures.Browser fresh() {
        var browser = new SecurityHttpFixtures.Browser();
        security().refresh(browser);
        return browser;
    }

    private ResponseEntity<String> accept(SecurityHttpFixtures.Browser browser, String username, String code, String password,
                                          String query) {
        HttpHeaders headers = browser.headers();
        headers.set(HttpHeaders.CONTENT_TYPE, InvitationIntegrationTest.FORM);
        return http.exchange(InvitationIntegrationTest.ACCEPT + query, HttpMethod.POST, new HttpEntity<>(
                InvitationIntegrationTest.form("username", username, "code", code, "password", password), headers), String.class);
    }
}
