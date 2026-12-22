package com.lky.kaipay.webhook.delivery;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.DefaultSchemePortResolver;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.ManagedHttpClientConnectionFactory;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.impl.routing.DefaultRoutePlanner;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.config.Http1Config;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.Timeout;

import java.io.IOException;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Plain HTTP to this computer only, for the local-demo mode. It resolves no name, follows no redirect, uses no proxy,
 * never retries and never reads a response body. Kept apart from {@link PinnedWebhookTransport}, so neither can send
 * to the other's destinations.
 */
public final class LocalWebhookTransport implements WebhookTransport {
    static final String PROOF_HEADER = "Webhook-Test-Proof";
    private static final int DEADLINE_SECONDS = 10;
    private static final DnsResolver LOOPBACK = new DnsResolver() {
        @Override public InetAddress[] resolve(String host) throws UnknownHostException {
            if (!"127.0.0.1".equals(host)) throw new UnknownHostException("Unapproved host");
            return new InetAddress[] {InetAddress.getByAddress(new byte[] {127, 0, 0, 1})};
        }
        @Override public String resolveCanonicalHostname(String host) { return "127.0.0.1"; }
    };
    private final LocalWebhookOrigins origins;
    private final ScheduledExecutorService cancellation = Executors.newSingleThreadScheduledExecutor(work -> {
        Thread thread = new Thread(work, "local-webhook-deadline");
        thread.setDaemon(true);
        return thread;
    });
    private final Set<HttpPost> active = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    LocalWebhookTransport(LocalWebhookOrigins origins) { this.origins = origins; }

    /** status is null if the receiver sent none that HTTP knows. proof is its proof header, or null for none or several. */
    public record Answer(WebhookResult result, Integer status, String proof) {}

    @Override public Response send(WebhookClaim claim, String signature) {
        Answer answer = post(claim.url(), claim.eventId(), claim.id(), claim.payload(), signature);
        return new Response(answer.result(), answer.status());
    }

    /** Checks the address again: the operator may have shortened the list since it was approved. */
    public Answer post(String url, UUID eventId, UUID deliveryId, byte[] body, String signature) {
        if (closed) return failed(WebhookResult.CANCELLED);
        if (body.length > 4096) return failed(WebhookResult.CONFIGURATION);
        URI destination;
        try { destination = origins.endpoint(url); }
        catch (IllegalArgumentException refused) { return failed(WebhookResult.UNSAFE_DESTINATION); }
        var request = new HttpPost(destination);
        request.setEntity(new ByteArrayEntity(body, ContentType.APPLICATION_JSON));
        request.setHeader("Webhook-Id", eventId.toString());
        request.setHeader("Webhook-Delivery-Id", deliveryId.toString());
        request.setHeader("Webhook-Signature", signature);
        request.setHeader("Connection", "close");
        var manager = PoolingHttpClientConnectionManagerBuilder.create().setMaxConnTotal(1).setMaxConnPerRoute(1)
                .setDnsResolver(LOOPBACK)
                .setConnectionFactory(ManagedHttpClientConnectionFactory.builder().http1Config(Http1Config.custom()
                        .setMaxHeaderCount(63).setMaxLineLength(4096).build()).build())
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(2))
                        .setSocketTimeout(Timeout.ofSeconds(3)).build()).build();
        var timedOut = new AtomicBoolean();
        active.add(request);
        try (var client = HttpClients.custom().setConnectionManager(manager)
                .setRoutePlanner(new DefaultRoutePlanner(DefaultSchemePortResolver.INSTANCE))
                .setConnectionReuseStrategy((sent, received, context) -> false).disableRedirectHandling().disableAutomaticRetries()
                .disableAuthCaching().disableCookieManagement().disableContentCompression().disableConnectionState()
                .setDefaultRequestConfig(RequestConfig.custom().setConnectionRequestTimeout(Timeout.ofMilliseconds(250))
                        .setResponseTimeout(Timeout.ofSeconds(3)).setAuthenticationEnabled(false).build())
                .setUserAgent("KaiPay-Webhooks/1").build()) {
            if (closed) return failed(WebhookResult.CANCELLED);
            var deadline = cancellation.schedule(() -> {
                timedOut.set(true);
                request.cancel();
                manager.close(CloseMode.IMMEDIATE);
            }, DEADLINE_SECONDS, TimeUnit.SECONDS);
            try {
                var response = client.executeOpen(null, request, null);
                try {
                    var proof = response.getHeaders(PROOF_HEADER);
                    int status = response.getCode();
                    // The database refuses any other status, and then the result could not be noted.
                    return new Answer(WebhookResult.http(status), status >= 100 && status <= 599 ? status : null, proof.length == 1 ? proof[0].getValue() : null);
                } finally {
                    // Closes the socket first, so closing the response can't read the rest of the body.
                    manager.close(CloseMode.IMMEDIATE);
                    try { response.close(); } catch (IOException ignored) { }
                }
            } catch (IOException failure) {
                return failed(timedOut.get() || failure instanceof SocketTimeoutException ? WebhookResult.TIMEOUT : WebhookResult.IO_ERROR);
            } finally { deadline.cancel(false); }
        } catch (IOException | RejectedExecutionException failure) {
            return failed(closed ? WebhookResult.CANCELLED : WebhookResult.IO_ERROR);
        } finally {
            active.remove(request);
            manager.close(CloseMode.IMMEDIATE);
        }
    }

    private static Answer failed(WebhookResult result) { return new Answer(result, null, null); }

    @Override public void close() {
        closed = true;
        active.forEach(HttpPost::cancel);
        cancellation.shutdownNow();
    }
}
