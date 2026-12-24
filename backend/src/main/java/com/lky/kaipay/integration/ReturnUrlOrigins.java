package com.lky.kaipay.integration;

import com.lky.kaipay.common.net.LocalAddresses;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/** The servers on this computer to which the payer's page may lead back, listed by the operator. Empty: it never does. */
@Component
class ReturnUrlOrigins {
    private static final String PROPERTY = "kaipay.checkout.return-origins";
    private final LocalAddresses addresses;

    ReturnUrlOrigins(Environment environment, CheckoutPage page) {
        String configured = environment.getProperty(PROPERTY, "").strip();
        if (!configured.isEmpty() && !page.enabled()) {
            throw new IllegalStateException(PROPERTY + " requires kaipay.checkout.page-origin");
        }
        addresses = configured.isEmpty() ? new LocalAddresses(List.of())
                : LocalAddresses.of(PROPERTY, configured, Set.of(page.port(), environment.getProperty("server.port", Integer.class, 8080)));
    }

    boolean enabled() { return !list().isEmpty(); }

    List<String> list() { return addresses.origins(); }

    boolean allows(String url) { return addresses.allows(url); }
}
