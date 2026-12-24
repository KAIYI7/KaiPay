package com.lky.kaipay.integration;

import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Where the payer's page is served. Without an address there are no checkouts. The page needs no sign-in, so it is
 * allowed on this computer only.
 */
@Component
public class CheckoutPage {
    private static final String PROPERTY = "kaipay.checkout.page-origin";
    /** Exactly localhost: at 127.0.0.1 the browser would also send the cookies of a merchant's site on this computer. */
    private static final Pattern ORIGIN = Pattern.compile("http://localhost:([1-9][0-9]{0,4})");
    private final String origin;

    public CheckoutPage(Environment environment, IntegrationProperties integrations) {
        origin = environment.getProperty(PROPERTY, "").strip();
        if (origin.isEmpty()) return;
        var port = ORIGIN.matcher(origin);
        if (!port.matches() || Integer.parseInt(port.group(1)) > 65_535) {
            throw new IllegalStateException(PROPERTY + " must be exactly http://localhost:<port>");
        }
        if (!environment.acceptsProfiles(Profiles.of("local"))
                || !Set.of("127.0.0.1", "::1", "localhost").contains(environment.getProperty("server.address", ""))) {
            throw new IllegalStateException(PROPERTY + " requires the local profile and a loopback bind address");
        }
        if (!integrations.merchantManaged()) {
            throw new IllegalStateException(PROPERTY + " requires kaipay.integrations.merchant-managed=true");
        }
        // Otherwise the page would open, and only Pay would be refused: browsers send an Origin with a POST.
        if (Arrays.stream(environment.getProperty("kaipay.security.allowed-origins", "").split(",")).noneMatch(origin::equals)) {
            throw new IllegalStateException(PROPERTY + " must also be listed in kaipay.security.allowed-origins");
        }
    }

    boolean enabled() { return !origin.isEmpty(); }

    /** Only while enabled. */
    int port() { return Integer.parseInt(origin.substring(origin.lastIndexOf(':') + 1)); }

    /** The token is after the #, so a browser sends it to no server and in no Referer. */
    String link(CheckoutToken token) { return origin + "/pay#" + token.text(); }
}
