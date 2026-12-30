package com.lky.experimental.bridge;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;

/**
 * What the build on Spring Boot 3.4.3 wrote and answered still holds. That build wrote the snapshots in the test
 * resources itself, from invented events. A stored event is recognised before its time is checked, and a confirmed
 * checkout stays confirmed, so the result does not depend on the time of the run.
 */
class PreviousVersionCompatibilityTest {
    static final Path SNAPSHOTS = Path.of("src/test/resources/snapshots-written-by-spring-boot-3.4.3");
    @TempDir Path directory;

    ServletWebServerApplicationContext start(String mode) {
        ObservedModeApplicationTest application = new ObservedModeApplicationTest();
        application.directory = directory;
        return switch (mode) {
            case "observed" -> application.start("50");
            case "watch" -> application.start(null, "--BRIDGE_INTEGRATION_OBSERVED_WATCHES=true");
            default -> application.start(null);
        };
    }

    @ParameterizedTest @CsvSource({"synthetic, 4", "observed, 1", "watch, 2"})
    void snapshotLoadsIsWrittenBackWithTheSameBytesAndStillRecognisesItsEvents(String mode, int events) throws Exception {
        Path file = directory.resolve("state.json");
        byte[] written = Files.readAllBytes(SNAPSHOTS.resolve(mode + ".json"));
        Files.write(file, written);
        try (var context = start(mode); HttpClient client = HttpClient.newHttpClient()) {
            ObjectMapper production = context.getBean(ObjectMapper.class);
            Class<?> type = mode.equals("watch") ? Model.WatchSnapshot.class : Model.Snapshot.class;
            assertThat(production.writeValueAsString(production.readValue(written, type))).isEqualTo(new String(written, java.nio.charset.StandardCharsets.UTF_8));

            int port = context.getWebServer().getPort();
            JsonNode before = new ObjectMapper().readTree(written);
            assertThat(before.get("observations")).hasSize(events);
            for (JsonNode observation : before.get("observations")) {
                boolean simulated = observation.at("/candidate/source").asText().equals("SIMULATED");
                HttpResponse<String> repeated = IntegrationApplicationTest.send(client, port, "POST", simulated ? "/api/observations" : "/api/notification-candidates",
                        simulated ? BridgeHttpTest.DEVICE : NotificationHttpTest.LIVE, observation.get("candidate").toString());
                assertThat(repeated.statusCode()).as(repeated.body()).isEqualTo(200);
                assertThat(repeated.body()).isEqualTo(observation.toString());
            }
            for (JsonNode request : before.path("requests")) {
                if (!request.get("status").asText().equals("MANUALLY_CONFIRMED")) continue;
                HttpResponse<String> checkout = IntegrationApplicationTest.send(client, port, "GET", IntegrationHttpTest.ROUTE + request.get("integrationReference").asText(), IntegrationHttpTest.INTEGRATION, null);
                assertThat(checkout.statusCode()).isEqualTo(200);
                assertThat(new ObjectMapper().readTree(checkout.body()).get("status").asText()).isEqualTo("MANUALLY_CONFIRMED");
            }
        }
        assertThat(new ObjectMapper().readTree(file.toFile()).get("observations")).isEqualTo(new ObjectMapper().readTree(written).get("observations"));
    }

    /** Without its strict settings Jackson would read 3 as the fourth status, MANUALLY_CONFIRMED. */
    @Test void snapshotWithANumberForAStatusStillPreventsStartup() throws Exception {
        String written = Files.readString(SNAPSHOTS.resolve("synthetic.json"));
        Files.writeString(directory.resolve("state.json"), written.replace("\"AWAITING_PAYMENT\"", "3"));
        assertThatThrownBy(() -> start("synthetic").close()).hasRootCauseMessage("Experimental store unavailable");
    }

    @Test void preflightFromAnotherOriginIsStillRefused() throws Exception {
        try (var context = start("synthetic"); HttpClient client = HttpClient.newHttpClient()) {
            String self = "http://127.0.0.1:" + context.getWebServer().getPort();
            for (String origin : new String[]{"https://other.example", "null", "http://%zz", self}) {
                HttpResponse<String> answer = client.send(HttpRequest.newBuilder(URI.create(self + "/api/state")).header("Authorization", "Bearer " + BridgeHttpTest.RECEIVER)
                        .header("Origin", origin).header("Access-Control-Request-Method", "GET").method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
                assertThat(answer.statusCode()).as(origin).isEqualTo(origin.equals(self) ? 200 : 403);
                assertThat(answer.body()).isEqualTo(origin.equals(self) ? "" : "Invalid CORS request");
                assertThat(answer.headers().map()).doesNotContainKey("access-control-allow-origin");
            }
        }
    }

    /** Tomcat refuses TRACE before any filter runs. Its answer has no body: no path, no time, no framework wording. */
    @Test void traceIsStillRefusedWithAnEmptyAnswer() throws Exception {
        try (var context = start("synthetic"); HttpClient client = HttpClient.newHttpClient()) {
            for (String path : new String[]{"/", "/api/state", "/not-a-route"}) {
                HttpResponse<String> refused = IntegrationApplicationTest.send(client, context.getWebServer().getPort(), "TRACE", path, null, null);
                assertThat(refused.statusCode()).isEqualTo(405);
                assertThat(refused.body()).isEmpty();
                assertThat(refused.headers().firstValue("Content-Type")).isEmpty();
            }
        }
    }
}
