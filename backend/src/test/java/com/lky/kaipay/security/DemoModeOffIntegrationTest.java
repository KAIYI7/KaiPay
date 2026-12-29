package com.lky.kaipay.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lky.kaipay.AbstractPostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** An ordinary installation: the demo mode is off unless it is switched on, and then nothing of it can be noticed. */
class DemoModeOffIntegrationTest extends AbstractPostgresIntegrationTest {
    @Autowired private TestRestTemplate http;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper mapper;
    @Autowired private ApplicationContext application;
    @Autowired @Qualifier("requestMappingHandlerMapping") private RequestMappingHandlerMapping routes;

    @Test void nothingOfItExists() {
        assertThat(application.getEnvironment().getProperty("kaipay.demo.enabled")).isEqualTo("false");
        assertThat(application.getBeanNamesForType(DemoConfiguration.class)).isEmpty();
        assertThat(application.getBeanNamesForType(DemoSandboxes.class)).isEmpty();
        assertThat(application.getBeanNamesForType(DemoController.class)).isEmpty();
        assertThat(application.getBeansOfType(SecurityFilterChain.class).values()).isNotEmpty().allSatisfy(chain ->
                assertThat(chain.getFilters()).noneMatch(filter -> filter instanceof DemoModeFilter || filter instanceof DemoSandboxFilter));
        assertThat(routes.getHandlerMethods().keySet()).noneMatch(route -> route.toString().contains("/v1/demo"));
    }

    @Test void itsAddressIsRefusedLikeAnyUnknownOneAndCreatesNothing() throws Exception {
        long users = jdbc.queryForObject("SELECT count(*) FROM demo_users", Long.class);
        long merchants = jdbc.queryForObject("SELECT count(*) FROM merchants", Long.class);
        var stranger = new SecurityHttpFixtures.Browser();
        security().refresh(stranger);
        var refused = post(DemoModeFilter.START, stranger);
        assertThat(refused.getStatusCode().value()).isEqualTo(401);
        assertThat(answer(refused)).isEqualTo(answer(post("/v1/no-such-route", stranger)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM demo_users", Long.class)).isEqualTo(users);

        for (String role : new String[]{"MERCHANT", "ADMIN"}) {
            var user = security().login(security().provision(role, true));
            refused = post(DemoModeFilter.START, user);
            assertThat(refused.getStatusCode().value()).isEqualTo(403);
            assertThat(answer(refused)).isEqualTo(answer(post("/v1/no-such-route", user)));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM merchants", Long.class)).isEqualTo(merchants);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PUT /v1/payments application/x-www-form-urlencoded 5000000 401", "PATCH /anything application/x-www-form-urlencoded 5000000 401",
            "DELETE /anything application/x-www-form-urlencoded 5000000 401", "POST /v1/payments multipart/form-data;boundary=b 5000000 401",
            "POST /v1/auth/login multipart/form-data;boundary=b 5000000 401"})
    void aStrangerIsRefusedWithoutReadingALargeForm(String request) throws Exception {
        String[] parts = request.split(" ");
        var server = URI.create(http.getRootUri());
        try (var socket = new Socket(server.getHost(), server.getPort())) {
            socket.setSoTimeout(5000);
            // Announces a body and never sends it. If anything waited for it, there would be no answer.
            socket.getOutputStream().write((parts[0] + " " + parts[1] + " HTTP/1.1\r\nHost: " + server.getAuthority() + "\r\nContent-Type: " + parts[2]
                    + "\r\nContent-Length: " + parts[3] + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            assertThat(new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine())
                    .startsWith("HTTP/1.1 " + parts[4]);
        }
    }

    private ResponseEntity<String> post(String path, SecurityHttpFixtures.Browser browser) {
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(browser.headers()), String.class);
    }
    private String answer(ResponseEntity<String> response) throws Exception {
        return response.getStatusCode() + mapper.<ObjectNode>valueToTree(mapper.readTree(response.getBody())).without(java.util.List.of("path", "timestamp")).toString();
    }
}
