package com.lky.kaipay.webhook.delivery;

import com.lky.kaipay.common.net.LocalAddresses;

import java.net.URI;
import java.util.List;
import java.util.Set;

/**
 * The only destinations of the local-demo mode: up to four exact origins on this computer, listed by the operator. In
 * every other mode the list is empty, so nothing can be sent.
 */
public final class LocalWebhookOrigins {
    private final LocalAddresses addresses;

    private LocalWebhookOrigins(LocalAddresses addresses) { this.addresses = addresses; }

    static LocalWebhookOrigins none() { return new LocalWebhookOrigins(new LocalAddresses(List.of())); }

    /** configured is a comma-separated list. ownPort is KaiPay's port, which must never receive its own events. */
    static LocalWebhookOrigins of(String configured, int ownPort) {
        return new LocalWebhookOrigins(LocalAddresses.of("kaipay.webhooks.local-demo.origins", configured, Set.of(ownPort)));
    }

    public boolean enabled() { return !list().isEmpty(); }

    public List<String> list() { return addresses.origins(); }

    /** Refuses anything but a listed origin and a simple path. */
    public URI endpoint(String url) {
        if (!addresses.allows(url)) throw new IllegalArgumentException("Not an allowed callback address");
        return URI.create(url);
    }
}
