package com.lky.kaipay.security;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;

import java.net.InetAddress;
import java.net.URI;
import java.util.Set;
import org.springframework.boot.convert.DurationStyle;

/** Fail closed on browser-session, unreviewed proxy and management endpoint configuration. */
@Component
public class SecurityConfigurationGuard implements InitializingBean {
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "::1", "localhost");
    private final Environment environment;
    public SecurityConfigurationGuard(Environment environment) { this.environment = environment; }
    @Override public void afterPropertiesSet() {
        long formBytes = DataSize.parse(environment.getProperty("server.tomcat.max-http-form-post-size", "8KB")).toBytes();
        if (formBytes <= 0 || formBytes > 8192) {
            throw new IllegalStateException("Form parameter parsing requires a positive limit of at most 8KB");
        }
        if (!"none".equalsIgnoreCase(environment.getProperty("server.forward-headers-strategy", "none"))) {
            throw new IllegalStateException("Forwarded headers require a separately reviewed trusted proxy boundary");
        }
        // Boot can enable RemoteIpValve from either header even when the strategy is NONE.
        for (String header : new String[]{"remote-ip-header", "protocol-header"}) {
            if (!environment.getProperty("server.tomcat.remoteip." + header, "").isBlank()) {
                throw new IllegalStateException("Native forwarded headers require a separately reviewed trusted proxy boundary");
            }
        }
        boolean local = environment.acceptsProfiles(Profiles.of("local"));
        if (local && environment.acceptsProfiles(Profiles.of("prod", "production", "public", "public-demo"))) {
            throw new IllegalStateException("Local HTTP cannot be combined with deployment profiles");
        }
        if (local && !LOOPBACK.contains(environment.getProperty("server.address", ""))) {
            throw new IllegalStateException("Local HTTP profile requires a loopback bind address");
        }
        if (!local && !Boolean.parseBoolean(environment.getProperty("server.servlet.session.cookie.secure", "true"))) {
            throw new IllegalStateException("Secure session cookies are required outside the local profile");
        }
        if (!Boolean.parseBoolean(environment.getProperty("server.servlet.session.cookie.http-only", "true"))) {
            throw new IllegalStateException("HttpOnly session cookies are required");
        }
        if (!Set.of("strict", "lax").contains(environment.getProperty("server.servlet.session.cookie.same-site", "strict").toLowerCase(java.util.Locale.ROOT))) {
            throw new IllegalStateException("Session cookies require SameSite strict or lax");
        }
        if (!"cookie".equalsIgnoreCase(environment.getProperty("server.servlet.session.tracking-modes", "cookie"))) {
            throw new IllegalStateException("Only cookie session tracking is allowed");
        }
        if (!environment.getProperty("server.servlet.session.cookie.domain", "").isBlank()) {
            throw new IllegalStateException("Session cookies must be host-only");
        }
        if (Boolean.parseBoolean(environment.getProperty("server.servlet.session.persistent", "false"))) {
            throw new IllegalStateException("Demo sessions must remain in memory only");
        }
        long timeoutSeconds = DurationStyle.detectAndParse(environment.getProperty("server.servlet.session.timeout", "20m")).toSeconds();
        // Tomcat exposes the idle timeout as signed integer seconds; overflow can disable expiry.
        if (timeoutSeconds < 60 || timeoutSeconds > Integer.MAX_VALUE) {
            throw new IllegalStateException("Session idle timeout must fit positive container seconds and be at least one minute");
        }
        for (String origin : environment.getProperty("kaipay.security.allowed-origins", "").split(",")) {
            if (origin.isBlank()) continue;
            URI uri = URI.create(origin);
            if (origin.contains("*") || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                    || uri.getFragment() != null || (uri.getPath() != null && !uri.getPath().isEmpty())
                    || !("https".equals(uri.getScheme()) || local && "http".equals(uri.getScheme()))) {
                throw new IllegalStateException("CORS requires exact HTTPS origins outside local development");
            }
        }
        checkManagementEndpoints();
        checkTrustedProxy(local);
        checkSharedState();
        checkDemoMode();
    }
    /** The one sender whose word on the client's address counts. A range or a name would trust computers nobody named. */
    private void checkTrustedProxy(boolean local) {
        String proxy = environment.getProperty("kaipay.security.trusted-proxy", "");
        if (proxy.isBlank()) return;
        InetAddress address;
        try {
            address = InetAddress.ofLiteral(proxy);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("The trusted proxy must be one exact IP address");
        }
        if (address.isAnyLocalAddress() || address.isMulticastAddress()) {
            throw new IllegalStateException("The trusted proxy must be one exact IP address");
        }
        if (local && !address.isLoopbackAddress()) {
            throw new IllegalStateException("Local HTTP profile requires a loopback proxy");
        }
    }
    /** Whoever can read or write shared sessions can act as a signed-in user, and the connection is not encrypted. */
    private void checkSharedState() {
        String prefix = "kaipay.shared-state.";
        String mode = environment.getProperty(prefix + "mode", "none");
        if (!Set.of("none", "redis").contains(mode)) throw new IllegalStateException("Shared state must be none or redis");
        if ("none".equals(mode)) return;
        if (!LOOPBACK.contains(environment.getProperty(prefix + "redis.host", ""))) {
            throw new IllegalStateException("Shared state requires Redis on a loopback address");
        }
        if (environment.getProperty(prefix + "redis.username", "").isBlank()
                || environment.getProperty(prefix + "redis.password", "").isBlank()) {
            throw new IllegalStateException("Shared state requires a Redis user and password");
        }
        // It would override server.servlet.session.timeout, which is checked above.
        if (!environment.getProperty("spring.session.timeout", "").isBlank()) {
            throw new IllegalStateException("Set the idle timeout with server.servlet.session.timeout only");
        }
    }
    /**
     * The public demo lets strangers in without an account. The features below have their own way in, past the demo's rules,
     * or make the server call other computers. Its limits count in one process only.
     */
    private void checkDemoMode() {
        if (!environment.getProperty("kaipay.demo.enabled", Boolean.class, false)) return;
        if (environment.getProperty("kaipay.integrations.enabled", Boolean.class, false)
                || environment.getProperty("kaipay.integrations.merchant-managed", Boolean.class, false)
                || !environment.getProperty("kaipay.checkout.page-origin", "").isBlank()
                || !"disabled".equals(environment.getProperty("kaipay.webhooks.mode", "disabled"))
                || !"none".equals(environment.getProperty("kaipay.shared-state.mode", "none"))) {
            throw new IllegalStateException("The demo mode cannot be combined with integrations, payer links, webhooks or shared state");
        }
    }
    /** Metrics have no password: they may only be read on this computer, on a port that serves nothing else. */
    private void checkManagementEndpoints() {
        int port = environment.getProperty("management.server.port", Integer.class, -1);
        if (port == -1) return;
        if (!environment.getProperty("kaipay.metrics.enabled", Boolean.class, false)) {
            throw new IllegalStateException("A management port requires the metrics profile, which owns its access rules");
        }
        if (!LOOPBACK.contains(environment.getProperty("management.server.address", ""))) {
            throw new IllegalStateException("Management endpoints require a loopback bind address");
        }
        if (port != 0 && port == environment.getProperty("server.port", Integer.class, 8080)) {
            throw new IllegalStateException("Management endpoints require their own port");
        }
        if (!Set.of("prometheus").equals(Binder.get(environment)
                .bind("management.endpoints.web.exposure.include", Bindable.setOf(String.class)).orElse(Set.of()))) {
            throw new IllegalStateException("Only the metrics endpoint may be exposed");
        }
    }
}
