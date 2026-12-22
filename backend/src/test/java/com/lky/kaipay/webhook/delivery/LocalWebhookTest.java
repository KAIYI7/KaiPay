package com.lky.kaipay.webhook.delivery;

import com.lky.kaipay.webhook.delivery.LocalWebhookReceiver.Reply;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import java.net.ServerSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Where the local-demo mode may send, what it signs with, and when it refuses to start. */
class LocalWebhookTest {
    private static final UUID KEY = UUID.fromString("11111111-2222-4333-8444-555555555555");
    private static final UUID MERCHANT = UUID.fromString("99999999-8888-4777-8666-555555555555");
    private final LocalWebhookReceiver receiver = LocalWebhookReceiver.SHARED;
    private final LocalWebhookOrigins origins = LocalWebhookOrigins.of(receiver.origin(), 28080);

    @BeforeEach void reset() { receiver.reset(); }

    @ParameterizedTest
    @ValueSource(strings = {"ORIGIN", "ORIGIN/hook?x=1", "ORIGIN/hook#x", "ORIGIN/a/../b", "ORIGIN/a//b", "ORIGIN/%68ook", "ORIGIN/hook ",
            " ORIGIN/hook", "ORIGIN/hook\n", "ORIGIN/hook;x", "ORIGIN0/hook", "ORIGIN@evil.example/hook", "ORIGIN\\hook", "ORIGIN.evil.example/hook",
            "http://user@127.0.0.1:PORT/hook", "http://localhost:PORT/hook", "http://127.0.0.2:PORT/hook", "http://127.1:PORT/hook",
            "http://2130706433:PORT/hook", "http://0x7f.0.0.1:PORT/hook", "http://[::1]:PORT/hook", "http://[::ffff:127.0.0.1]:PORT/hook",
            "http://0.0.0.0:PORT/hook", "HTTP://127.0.0.1:PORT/hook", "https://127.0.0.1:PORT/hook", "http://127.0.0.1/hook",
            "http://127.0.0.1:28080/hook", "http://127.0.0.1:1/hook", "http://169.254.169.254/hook", "//127.0.0.1:PORT/hook", ""})
    void everyOtherSpellingIsRefusedWithoutAConnection(String template) {
        String origin = receiver.origin();
        String url = template.replace("ORIGIN", origin).replace("PORT", origin.substring(origin.lastIndexOf(':') + 1));
        assertThatThrownBy(() -> origins.endpoint(url)).isInstanceOf(IllegalArgumentException.class);
        try (var transport = new LocalWebhookTransport(origins)) {
            assertThat(transport.post(url, KEY, KEY, new byte[] {1}, "s").result()).isEqualTo(WebhookResult.UNSAFE_DESTINATION);
        }
        assertThat(receiver.received()).isEmpty();
    }

    @Test void aSimplePathOnAListedOriginIsAllowed() {
        for (String path : List.of("/", "/hook", "/api/integrations/kaipay/events", "/a_b-c/9/")) {
            assertThat(origins.endpoint(receiver.origin() + path).getRawPath()).isEqualTo(path);
        }
        assertThat(origins.endpoint(receiver.origin() + "/" + "a".repeat(254))).isNotNull();
        assertThatThrownBy(() -> origins.endpoint(receiver.origin() + "/" + "a".repeat(255))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> origins.endpoint(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "http://127.0.0.1:28080", "http://127.0.0.1:0", "http://127.0.0.1:65536", "http://127.0.0.1", "http://127.0.0.1:9000/",
            "https://127.0.0.1:9000", "http://localhost:9000", "http://10.0.0.1:9000", "http://127.0.0.1:09000", "http://127.0.0.1:9000,",
            "http://127.0.0.1:9000,http://127.0.0.1:9000", "http://shop.example",
            "http://127.0.0.1:1,http://127.0.0.1:2,http://127.0.0.1:3,http://127.0.0.1:4,http://127.0.0.1:5"})
    void theOperatorsListTakesOnlyLoopbackPorts(String configured) {
        assertThatThrownBy(() -> LocalWebhookOrigins.of(configured, 28080)).isInstanceOf(IllegalStateException.class);
    }

    @Test void theModeStartsOnlyLocallyWithOriginsAndAMasterKey(@TempDir Path empty) throws Exception {
        var configuration = new WebhookRuntimeConfiguration();
        assertThat(configuration.localWebhookOrigins(new MockEnvironment()).enabled()).isFalse();
        assertThat(configuration.localWebhookOrigins(local().withProperty("kaipay.webhooks.mode", "disabled")).enabled())
                .as("origins alone switch nothing on").isFalse();
        var origins = configuration.localWebhookOrigins(local());
        assertThat(origins.list()).containsExactly(receiver.origin());
        assertThat(configuration.portalWebhookSecrets(origins, local()).reference(KEY)).startsWith("portal-v1_");

        var publicAddress = local().withProperty("server.address", "0.0.0.0");
        var noAddress = local().withProperty("server.address", "");
        var noProfile = local();
        noProfile.setActiveProfiles("test");
        for (var environment : List.of(publicAddress, noAddress, noProfile, local().withProperty("kaipay.webhooks.local-demo.origins", ""),
                local().withProperty("server.port", receiver.origin().substring(receiver.origin().lastIndexOf(':') + 1)),
                local().withProperty("kaipay.webhooks.mode", "LOCAL-DEMO"), local().withProperty("kaipay.webhooks.mode", "enabled"))) {
            assertThatThrownBy(() -> configuration.localWebhookOrigins(environment)).isInstanceOf(IllegalStateException.class);
        }
        RestrictedFiles.restrict(empty);
        assertThatThrownBy(() -> PortalWebhookSecrets.load("")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> PortalWebhookSecrets.load(empty.toString())).as("no file").isInstanceOf(IllegalStateException.class);
        Path shortKey = Files.write(empty.resolve(PortalWebhookSecrets.MASTER_FILE), new byte[31]);
        RestrictedFiles.restrict(shortKey);
        assertThatThrownBy(() -> PortalWebhookSecrets.load(empty.toString())).as("31 bytes").isInstanceOf(IllegalStateException.class);
    }

    private MockEnvironment local() {
        var environment = new MockEnvironment().withProperty("kaipay.webhooks.mode", "local-demo").withProperty("server.address", "127.0.0.1")
                .withProperty("server.port", "28080").withProperty("kaipay.webhooks.local-demo.origins", receiver.origin())
                .withProperty("kaipay.webhooks.secret-directory", receiver.directory().toString());
        environment.setActiveProfiles("local");
        return environment;
    }

    @Test void secretsAreCalculatedAndBoundToMerchantKeyAndMasterKey() throws Exception {
        byte[] master = counting();
        var secrets = PortalWebhookSecrets.load(LocalWebhookReceiver.secretDirectory(master).toString());
        String reference = secrets.reference(KEY);
        assertThat(reference).isEqualTo("portal-v1_" + LocalWebhookReceiver.hmac(master, ascii("kaipay-webhook-master-check-v1")).substring(0, 16) + "_" + KEY);
        byte[] secret = secrets.secret(MERCHANT, KEY, reference);
        assertThat(HexFormat.of().formatHex(secret)).isEqualTo(
                LocalWebhookReceiver.hmac(master, ascii("kaipay-webhook-secret-v1\n" + MERCHANT + "\n" + KEY)));
        assertThat(secrets.secret(KEY, KEY, reference)).as("another merchant").isNotEqualTo(secret);

        master[0] = 1;
        var changed = PortalWebhookSecrets.load(LocalWebhookReceiver.secretDirectory(master).toString());
        assertThatThrownBy(() -> changed.secret(MERCHANT, KEY, reference)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> secrets.secret(MERCHANT, MERCHANT, reference)).as("another key").isInstanceOf(IllegalStateException.class);
        secrets.close();
        assertThatThrownBy(() -> secrets.secret(MERCHANT, KEY, reference)).as("closed").isInstanceOf(IllegalStateException.class);
    }

    /** The vectors in docs/webhooks.md, calculated outside this code. */
    @Test void signatureAndProofMatchThePublishedVectors() {
        byte[] payment = ascii("{\"id\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\",\"type\":\"payment.authorized\",\"version\":1,\"occurred_at\":\"2026-12-23T00:00:00Z\","
                + "\"merchant_id\":\"99999999-8888-4777-8666-555555555555\",\"data\":{\"payment_id\":\"12345678-1234-4234-8234-123456789abc\","
                + "\"amount_cents\":863,\"currency\":\"MYR\",\"status\":\"AUTHORIZED\"}}");
        assertThat(WebhookSigner.sign(counting(), KEY, 1_798_000_000L, payment)).isEqualTo("t=1798000000,kid=" + KEY
                + ",v1=d946af1342f2adf2ba3a682557dd38e0767892f3b8241c9700a95878bfe240fd");
        byte[] test = ascii("{\"id\":\"bbbbbbbb-cccc-4ddd-8eee-ffffffffffff\",\"type\":\"webhook.test\",\"version\":1,\"occurred_at\":\"2026-12-23T00:00:00Z\","
                + "\"merchant_id\":\"99999999-8888-4777-8666-555555555555\",\"data\":{\"challenge\":\"00112233445566778899aabbccddeeff\"}}");
        assertThat(WebhookSigner.sign(counting(), KEY, 1_798_000_000L, test)).endsWith(",v1=b4606b1447f583659ca9e4180fd232e3c84e5b7496d0afd04853c42084119777");
        assertThat(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(counting())).isEqualTo("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8");
        assertThat(WebhookSigner.proof(counting(), KEY, "00112233445566778899aabbccddeeff"))
                .isEqualTo("v1=a7d8eaa63b5e1c40753ed7d837199ccbf3003737510a305167cadabc9c1fa706");
    }

    @Test void theTransportFollowsNoRedirectAndPassesOnOnlyASingleProof() {
        try (var transport = new LocalWebhookTransport(origins)) {
            receiver.answer(message -> new Reply(307, Map.of("Location", receiver.origin() + "/elsewhere", "Webhook-Test-Proof", "v1=x")));
            var redirected = post(transport);
            assertThat(redirected).isEqualTo(new LocalWebhookTransport.Answer(WebhookResult.HTTP_TERMINAL, 307, "v1=x"));
            assertThat(receiver.received()).hasSize(1).first().satisfies(message -> {
                assertThat(message.method()).isEqualTo("POST");
                assertThat(message.path()).isEqualTo("/hook");
                assertThat(message.headers()).containsEntry("webhook-id", KEY.toString()).containsEntry("webhook-delivery-id", MERCHANT.toString())
                        .containsEntry("webhook-signature", "signature").containsEntry("content-type", "application/json; charset=UTF-8")
                        .doesNotContainKeys("cookie", "authorization");
            });
            receiver.answer(message -> new Reply(200, Map.of("Content-Security-Policy", "x".repeat(2000))));
            assertThat(post(transport)).as("an ordinary long header").isEqualTo(new LocalWebhookTransport.Answer(WebhookResult.ACCEPTED, 200, null));
            transport.close();
            assertThat(post(transport).result()).isEqualTo(WebhookResult.CANCELLED);
        }
    }

    @Test void twoProofsAnEndlessBodyAndASilentServerAreHandled() throws Exception {
        try (var server = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
             var transport = new LocalWebhookTransport(LocalWebhookOrigins.of("http://127.0.0.1:" + server.getLocalPort(), 28080))) {
            String url = "http://127.0.0.1:" + server.getLocalPort() + "/hook";
            serve(server, "HTTP/1.1 200 OK\r\nWebhook-Test-Proof: v1=a\r\nWebhook-Test-Proof: v1=b\r\nContent-Length: 1000000\r\n\r\n");
            Instant started = Instant.now();
            assertThat(transport.post(url, KEY, KEY, new byte[] {1}, "s")).isEqualTo(new LocalWebhookTransport.Answer(WebhookResult.ACCEPTED, 200, null));
            assertThat(Duration.between(started, Instant.now())).as("the body is not awaited").isLessThan(Duration.ofSeconds(2));
            serve(server, "HTTP/1.1 999 Odd\r\nContent-Length: 0\r\n\r\n");
            assertThat(transport.post(url, KEY, KEY, new byte[] {1}, "s")).as("a status that can't be stored")
                    .isEqualTo(new LocalWebhookTransport.Answer(WebhookResult.HTTP_TERMINAL, null, null));
            serve(server, "");
            assertThat(transport.post(url, KEY, KEY, new byte[] {1}, "s").result()).isEqualTo(WebhookResult.TIMEOUT);
        }
        assertThat(new LocalWebhookTransport(LocalWebhookOrigins.of("http://127.0.0.1:1", 28080))
                .post("http://127.0.0.1:1/hook", KEY, KEY, new byte[] {1}, "s").result()).isEqualTo(WebhookResult.IO_ERROR);
    }

    /** Sends the text and then keeps the connection open for a while. */
    private static void serve(ServerSocket server, String response) {
        Thread.startVirtualThread(() -> {
            try (var socket = server.accept()) {
                socket.getOutputStream().write(ascii(response));
                socket.getOutputStream().flush();
                Thread.sleep(6000);
            } catch (Exception ignored) { /* The client closed the connection. */ }
        });
    }

    private LocalWebhookTransport.Answer post(LocalWebhookTransport transport) {
        return transport.post(receiver.origin() + "/hook", KEY, MERCHANT, ascii("{\"id\":\"x\"}"), "signature");
    }

    private static byte[] counting() {
        byte[] bytes = new byte[32];
        for (int i = 0; i < 32; i++) bytes[i] = (byte) i;
        return bytes;
    }

    private static byte[] ascii(String text) { return text.getBytes(StandardCharsets.US_ASCII); }
}
