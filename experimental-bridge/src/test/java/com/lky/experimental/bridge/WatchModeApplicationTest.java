package com.lky.experimental.bridge;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;

/** Watch mode through the real application over loopback HTTP: settings, the wire contract and which routes exist. */
class WatchModeApplicationTest {
    static final String WATCHES = "/api/integrations/watches/", LIVE_ROUTE = "/api/notification-candidates";
    static final String INTEGRATION = IntegrationHttpTest.INTEGRATION, LIVE = NotificationHttpTest.LIVE, RECEIVER = BridgeHttpTest.RECEIVER;
    @TempDir Path directory;
    final ObjectMapper mapper = new ObjectMapper();

    ServletWebServerApplicationContext start(String... overrides) {
        Map<String, String> args = new LinkedHashMap<>(); // keyed: Spring joins repeated command-line keys
        List<String> all = new ArrayList<>(List.of("--spring.config.location=classpath:/application.properties",
                "--server.address=127.0.0.1", "--server.port=0", "--server.forward-headers-strategy=NONE", "--bridge.enabled=true",
                "--bridge.receiver-token=" + RECEIVER, "--bridge.device-token=" + BridgeHttpTest.DEVICE,
                "--bridge.live-device-token=" + LIVE, "--bridge.live-device-id=" + NotificationCandidateTest.DEVICE_ID,
                "--bridge.integration-token=" + INTEGRATION, "--bridge.store=" + directory.resolve("state.json"), "--bridge.qr-directory=",
                "--BRIDGE_INTEGRATION_OBSERVED_WATCHES=true"));
        all.addAll(List.of(overrides));
        for (String arg : all) args.put(arg.substring(0, arg.indexOf('=')), arg);
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(BridgeApplication.class).run(args.values().toArray(String[]::new));
    }

    record Caller(HttpClient client, int port, ObjectMapper mapper) {
        HttpResponse<String> send(String method, String path, String token, String body) throws Exception {
            return IntegrationApplicationTest.send(client, port, method, path, token, body);
        }
        void expect(int status, String error, String method, String path, String token, String body) throws Exception {
            HttpResponse<String> answer = send(method, path, token, body);
            assertThat(answer.statusCode()).as(method + " " + path + " " + answer.body()).isEqualTo(status);
            assertThat(answer.body()).isEqualTo("{\"error\":\"" + error + "\"}");
        }
        JsonNode ok(int status, String method, String path, String token, String body) throws Exception {
            HttpResponse<String> answer = send(method, path, token, body);
            assertThat(answer.statusCode()).as(method + " " + path + " " + answer.body()).isEqualTo(status);
            return mapper.readTree(answer.body());
        }
    }

    @Test void theWholeContractOverHttp() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String reference = UUID.randomUUID().toString(), path = WATCHES + reference;
        try (var context = ObservedModeApplicationTest.capturing(out, () -> start()); HttpClient client = HttpClient.newHttpClient()) {
            Caller http = new Caller(client, context.getWebServer().getPort(), mapper);
            JsonNode created = http.ok(201, "PUT", path, INTEGRATION, IntegrationHttpTest.body(2000));
            List<String> names = new ArrayList<>(); created.fieldNames().forEachRemaining(names::add);
            assertThat(names).containsExactly("reference", "watchId", "amountMinor", "status", "seen", "unclear", "createdAt", "expiresAt", "evidenceMode");
            assertThat(created.get("reference").asText()).isEqualTo(reference);
            assertThat(created.get("status").asText()).isEqualTo("WATCHING");
            assertThat(created.get("evidenceMode").asText()).isEqualTo("OBSERVED_NOTIFICATION");
            assertThat(created.get("createdAt").asText()).endsWith("Z");
            http.ok(200, "PUT", path, INTEGRATION, IntegrationHttpTest.body(2000));
            http.expect(409, "REFERENCE_CONFLICT", "PUT", path, INTEGRATION, IntegrationHttpTest.body(2001));
            http.expect(409, "SAME_AMOUNT_HELD", "PUT", WATCHES + UUID.randomUUID(), INTEGRATION, IntegrationHttpTest.body(2000));
            http.expect(422, "CURRENCY_INVALID", "PUT", path, INTEGRATION, "{\"amountMinor\":2000,\"currency\":\"SGD\"}");
            http.expect(404, "REFERENCE_NOT_FOUND", "GET", WATCHES + UUID.randomUUID(), INTEGRATION, null);

            // Two equal payments. The answer has the shape the companion checks: its own candidate and a known disposition.
            String first = ObservedModeApplicationTest.genuine(2000);
            JsonNode stored = http.ok(200, "POST", LIVE_ROUTE, LIVE, first);
            assertThat(stored.get("disposition").asText()).isEqualTo("MATCHED");
            mapper.readTree(first).properties().forEach(e -> assertThat(stored.get("candidate").get(e.getKey())).as(e.getKey()).isEqualTo(e.getValue()));
            http.ok(200, "POST", LIVE_ROUTE, LIVE, ObservedModeApplicationTest.genuine(2000));
            assertThat(http.ok(200, "GET", path, INTEGRATION, null).get("seen").asInt()).isEqualTo(2);
            String invalidate = LIVE_ROUTE + "/" + stored.get("candidate").get("eventId").asText() + "/invalidate";
            assertThat(http.ok(200, "POST", invalidate, LIVE, "{\"reason\":\"NOTIFICATION_CHANGED\"}").get("disposition").asText()).isEqualTo("INVALIDATED");
            JsonNode after = http.ok(200, "GET", path, INTEGRATION, null);
            assertThat(after.get("seen").asInt()).isEqualTo(1);
            assertThat(after.get("unclear").asInt()).isEqualTo(1);
            http.expect(422, "GENUINE_DISABLED", "POST", LIVE_ROUTE, LIVE, ObservedModeApplicationTest.genuine(1999));

            // Each credential opens only its own routes.
            for (String wrong : new String[]{RECEIVER, LIVE, BridgeHttpTest.DEVICE, null}) http.expect(401, "UNAUTHORIZED", "GET", path, wrong, null);
            http.expect(401, "UNAUTHORIZED", "POST", LIVE_ROUTE, INTEGRATION, first);
            http.expect(401, "UNAUTHORIZED", "GET", "/api/health", INTEGRATION, null);
            http.expect(405, "METHOD_INVALID", "POST", path, INTEGRATION, IntegrationHttpTest.body(2000));
            http.expect(404, "NOT_FOUND", "GET", path + "?x=1", INTEGRATION, null);
            http.expect(404, "NOT_FOUND", "GET", WATCHES + "ABCDEF00-0000-4000-8000-000000000000", INTEGRATION, null);
            assertThat(http.ok(200, "GET", "/api/health", RECEIVER, null).get("backendProcess").asText()).isEqualTo("RUNNING");

            // No page, checkout or receiver action exists.
            for (String gone : new String[]{"/", "/demo.js", "/checkout", "/api/state", "/api/checkout/" + reference, "/api/integrations/checkouts/" + reference})
                http.expect(404, "NOT_FOUND", "GET", gone, RECEIVER, null);
            for (String gone : new String[]{"/api/requests", "/api/observations", "/api/requests/" + reference + "/confirm"})
                http.expect(404, "NOT_FOUND", "POST", gone, RECEIVER, "{}");
        }
        assertThat(ObservedModeApplicationTest.bridgeLines(out)).first().isEqualTo("BRIDGE_MODE mode=WATCH qr=none live=true integration=true");
        assertThat(out.toString()).doesNotContain(LIVE, INTEGRATION, RECEIVER, reference, directory.toString());

        // A restart keeps the count, and no other mode opens the store.
        try (var context = start(); HttpClient client = HttpClient.newHttpClient()) {
            assertThat(new Caller(client, context.getWebServer().getPort(), mapper).ok(200, "GET", path, INTEGRATION, null).get("seen").asInt()).isEqualTo(1);
        }
        byte[] stored = Files.readAllBytes(directory.resolve("state.json"));
        String off = "--BRIDGE_INTEGRATION_OBSERVED_WATCHES=";
        for (String[] mode : new String[][]{{off}, {off, "--BRIDGE_INTEGRATION_OBSERVED_CHECKOUT_COUNT=2"}, {off, "--BRIDGE_INTEGRATION_OBSERVED_AMOUNT_MINOR=1"},
                {off, "--bridge.integration-token="}})
            assertThatThrownBy(() -> start(mode)).hasRootCauseMessage("Experimental store unavailable");
        assertThat(Files.readAllBytes(directory.resolve("state.json"))).isEqualTo(stored);
    }

    @Test void startupRefusesEveryOtherValueAndCombination() throws Exception {
        for (String value : new String[]{"TRUE", "1", "yes", "false", " true"})
            assertThatThrownBy(() -> start("--BRIDGE_INTEGRATION_OBSERVED_WATCHES=" + value)).as(value)
                    .hasRootCauseMessage("Observed watches must be exactly true, or absent");
        for (String other : new String[]{"--BRIDGE_INTEGRATION_OBSERVED_CHECKOUT_COUNT=2", "--BRIDGE_INTEGRATION_OBSERVED_AMOUNT_MINOR=1"})
            assertThatThrownBy(() -> start(other)).hasRootCauseMessage("Set either observed watches or observed checkouts, not both");
        assertThatThrownBy(() -> start("--bridge.integration-token=")).hasRootCauseMessage("Watch mode requires the integration credential");
        assertThatThrownBy(() -> start("--bridge.live-device-token=", "--bridge.live-device-id="))
                .hasRootCauseMessage("Watch mode requires the live device credential and UUID");
        assertThatThrownBy(() -> start("--bridge.qr-directory=" + directory))
                .hasRootCauseMessage("Integration mode is synthetic-only; a receiving QR must not be configured");
        assertThat(directory.resolve("state.json")).doesNotExist();
    }

    @Test void theWatchRouteDoesNotExistInOtherModes() throws Exception {
        try (var context = start("--BRIDGE_INTEGRATION_OBSERVED_WATCHES=", "--BRIDGE_INTEGRATION_OBSERVED_CHECKOUT_COUNT=2"); HttpClient client = HttpClient.newHttpClient()) {
            new Caller(client, context.getWebServer().getPort(), mapper)
                    .expect(404, "NOT_FOUND", "PUT", WATCHES + UUID.randomUUID(), INTEGRATION, IntegrationHttpTest.body(2000));
        }
    }
}
