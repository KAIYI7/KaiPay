package com.lky.kaipay.webhook.delivery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.springframework.test.context.DynamicPropertyRegistry;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * A merchant's server on this computer that checks signatures with its own code. There is one per test run, with one
 * throwaway master key: the workers of cached test contexts keep running, and they must all agree on both.
 */
public final class LocalWebhookReceiver {
    public static final LocalWebhookReceiver SHARED = new LocalWebhookReceiver();
    private static final Pattern SIGNATURE = Pattern.compile("t=(\\d{1,12}),kid=([0-9a-f-]{36}),v1=([0-9a-f]{64})");

    /** genuine: the signature is right for a secret this server knows, and the IDs agree. */
    public record Received(String method, String path, Map<String, String> headers, byte[] body, JsonNode json, String keyId, boolean genuine) {
        public boolean isTest() { return "webhook.test".equals(json.path("type").asText()); }
    }
    public record Reply(int status, Map<String, String> headers) {
        public static Reply of(int status) { return new Reply(status, Map.of()); }
    }

    private final HttpServer server;
    private final Path secretDirectory;
    private final Map<String, byte[]> secrets = new ConcurrentHashMap<>();
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private volatile Function<Received, Reply> answer = this::correct;

    private LocalWebhookReceiver() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
            byte[] master = new byte[32];
            new SecureRandom().nextBytes(master);
            secretDirectory = secretDirectory(master);
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
    }

    public static Path secretDirectory(byte[] master) throws IOException {
        Path directory = Files.createTempDirectory("kaipay-callback-test");
        Path file = Files.write(directory.resolve(PortalWebhookSecrets.MASTER_FILE), master);
        try {
            WebhookSecretsIntegrationTest.restrict(directory);
            WebhookSecretsIntegrationTest.restrict(file);
        } catch (Exception failure) { throw new IOException(failure); }
        file.toFile().deleteOnExit();
        return directory;
    }

    public void configure(DynamicPropertyRegistry registry) {
        registry.add("kaipay.webhooks.mode", () -> "local-demo");
        registry.add("kaipay.webhooks.local-demo.origins", this::origin);
        registry.add("kaipay.webhooks.secret-directory", secretDirectory::toString);
        registry.add("kaipay.webhooks.poll-interval-ms", () -> 200);
    }

    public String origin() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
    public Path directory() { return secretDirectory; }
    public List<Received> received() { return received; }
    public List<Received> events() { return received.stream().filter(message -> !message.isTest()).toList(); }
    public void trust(String keyId, String secret) { secrets.put(keyId, Base64.getUrlDecoder().decode(secret)); }
    public void answer(Function<Received, Reply> next) { answer = next; }
    public void reset() { received.clear(); secrets.clear(); answer = this::correct; }

    /** What the public contract asks of a receiver. */
    public Reply correct(Received message) {
        if (!message.genuine()) return Reply.of(401);
        return message.isTest() ? new Reply(200, Map.of("Webhook-Test-Proof", proof(message.keyId(), message.json().path("data").path("challenge").asText())))
                : Reply.of(200);
    }

    public String proof(String keyId, String challenge) {
        return "v1=" + hmac(secrets.get(keyId), ("test-v1\n" + keyId + "\n" + challenge).getBytes(StandardCharsets.US_ASCII));
    }

    static String hmac(byte[] secret, byte[]... parts) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            for (byte[] part : parts) mac.update(part);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            var headers = new ConcurrentHashMap<String, String>();
            exchange.getRequestHeaders().forEach((name, values) -> headers.put(name.toLowerCase(java.util.Locale.ROOT), String.join("|", values)));
            JsonNode json = new ObjectMapper().readTree(body);
            var signature = SIGNATURE.matcher(headers.getOrDefault("webhook-signature", ""));
            String keyId = signature.matches() ? signature.group(2) : "";
            byte[] secret = secrets.get(keyId);
            boolean genuine = secret != null && json != null
                    && Math.abs(System.currentTimeMillis() / 1000 - Long.parseLong(signature.group(1))) <= 300
                    && MessageDigest.isEqual(hmac(secret, ("v1\n" + keyId + "\n" + signature.group(1) + "\n").getBytes(StandardCharsets.US_ASCII), body)
                            .getBytes(StandardCharsets.US_ASCII), signature.group(3).getBytes(StandardCharsets.US_ASCII))
                    && json.path("id").asText().equals(headers.get("webhook-id"));
            var message = new Received(exchange.getRequestMethod(), exchange.getRequestURI().toString(), headers, body, json, keyId, genuine);
            received.add(message);
            Reply reply = answer.apply(message);
            reply.headers().forEach(exchange.getResponseHeaders()::add);
            exchange.sendResponseHeaders(reply.status(), -1);
        }
    }
}
