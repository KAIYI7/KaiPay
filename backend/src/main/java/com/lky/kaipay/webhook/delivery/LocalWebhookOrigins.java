package com.lky.kaipay.webhook.delivery;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The only destinations of the local-demo mode: up to four exact origins on this computer, listed by the operator. In
 * every other mode the list is empty, so nothing can be sent.
 */
public final class LocalWebhookOrigins {
    private static final Pattern ORIGIN = Pattern.compile("http://127\\.0\\.0\\.1:([1-9][0-9]{0,4})");
    private static final Pattern PATH = Pattern.compile("/(?:[A-Za-z0-9_-]+/)*[A-Za-z0-9_-]*");
    private final List<String> origins;

    private LocalWebhookOrigins(List<String> origins) { this.origins = origins; }

    static LocalWebhookOrigins none() { return new LocalWebhookOrigins(List.of()); }

    /** configured is a comma-separated list. ownPort is KaiPay's port, which must never receive its own events. */
    static LocalWebhookOrigins of(String configured, int ownPort) {
        List<String> origins = Arrays.stream(configured.split(",", -1)).map(String::strip).toList();
        if (origins.size() > 4 || origins.stream().distinct().count() != origins.size()) {
            throw new IllegalStateException("kaipay.webhooks.local-demo.origins needs one to four different origins");
        }
        for (String origin : origins) {
            var parts = ORIGIN.matcher(origin);
            if (!parts.matches() || Integer.parseInt(parts.group(1)) > 65_535 || Integer.parseInt(parts.group(1)) == ownPort) {
                throw new IllegalStateException("A local-demo origin must be exactly http://127.0.0.1:<port>, and not KaiPay's own port");
            }
        }
        return new LocalWebhookOrigins(origins);
    }

    public boolean enabled() { return !origins.isEmpty(); }

    public List<String> list() { return origins; }

    /** Compares text, so no other spelling of an address can pass. Refuses anything but a listed origin and a simple path. */
    public URI endpoint(String url) {
        for (String origin : origins) {
            if (url != null && url.startsWith(origin)) {
                String path = url.substring(origin.length());
                if (path.length() <= 255 && PATH.matcher(path).matches()) return URI.create(url);
            }
        }
        throw new IllegalArgumentException("Not an allowed callback address");
    }
}
