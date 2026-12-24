package com.lky.kaipay.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecurityConfigurationGuardUnitTest {
    @Test void invalidBrowserSessionConfigurationFailsClosed() {
        for (String[] setting : new String[][]{{"http-only", "false"}, {"same-site", "none"}, {"same-site", ""}}) {
            var environment = new MockEnvironment().withProperty("server.servlet.session.cookie." + setting[0], setting[1]);
            assertThatThrownBy(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet()).isInstanceOf(IllegalStateException.class);
        }
        var environment = new MockEnvironment().withProperty("server.servlet.session.tracking-modes", "url,cookie");
        assertThatThrownBy(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet()).isInstanceOf(IllegalStateException.class);
        for (String duration : new String[]{"0", "-5m", "10s"}) {
            var candidate = new MockEnvironment().withProperty("server.servlet.session.timeout", duration);
            assertThatThrownBy(() -> new SecurityConfigurationGuard(candidate).afterPropertiesSet()).isInstanceOf(IllegalStateException.class);
        }
    }
    @Test void secureDefaultsAllowSameOriginAndExactHttpsOnly() {
        var environment = new MockEnvironment();
        assertThatCode(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet()).doesNotThrowAnyException();
        environment.setProperty("kaipay.security.allowed-origins", "https://demo.example");
        assertThatCode(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet()).doesNotThrowAnyException();
        for (String origin : new String[]{"*", "https://*.example", "http://demo.example", "https://demo.example/path", "https://user@demo.example", "https://demo.example?x=y"}) {
            environment.setProperty("kaipay.security.allowed-origins", origin);
            assertThatThrownBy(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet()).isInstanceOf(IllegalStateException.class);
        }
    }
    @Test void testProfileCannotTurnOffSecureCookiesAndLocalMustBeLoopback() {
        var environment = new MockEnvironment().withProperty("server.servlet.session.cookie.secure", "false");
        environment.setActiveProfiles("test");
        assertThatThrownBy(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet()).isInstanceOf(IllegalStateException.class);
        environment.setActiveProfiles("local");
        environment.setProperty("server.address", "0.0.0.0");
        assertThatThrownBy(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet()).isInstanceOf(IllegalStateException.class);
        environment.setProperty("server.address", "127.0.0.1");
        assertThatCode(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet()).doesNotThrowAnyException();
        environment.setActiveProfiles("local", "public-demo");
        assertThatThrownBy(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet()).isInstanceOf(IllegalStateException.class);
    }
    @Test void forwardedHeadersCannotBeEnabledWithoutReviewedProxyBoundary() {
        for (String strategy : new String[]{"native", "framework", ""}) {
            var environment = new MockEnvironment().withProperty("server.forward-headers-strategy", strategy);
            assertThatThrownBy(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet())
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("trusted proxy");
        }
        // Native headers independently enable Tomcat's valve, including when strategy is NONE.
        for (String header : new String[]{"remote-ip-header", "protocol-header"}) {
            var environment = new MockEnvironment().withProperty("server.forward-headers-strategy", "NONE")
                    .withProperty("server.tomcat.remoteip." + header, "X-Client-Header");
            assertThatThrownBy(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet())
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("trusted proxy");
        }
        var environment = new MockEnvironment().withProperty("server.forward-headers-strategy", "NONE")
                .withProperty("spring.main.cloud-platform", "CLOUD_FOUNDRY");
        assertThatCode(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet()).doesNotThrowAnyException();
    }
    @Test void sessionCookiesRemainHostOnlyAndSessionsAreNeverPersisted() {
        var domain = new MockEnvironment().withProperty("server.servlet.session.cookie.domain", ".example.com");
        assertThatThrownBy(() -> new SecurityConfigurationGuard(domain).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("host-only");
        var persistent = new MockEnvironment().withProperty("server.servlet.session.persistent", "true");
        assertThatThrownBy(() -> new SecurityConfigurationGuard(persistent).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("memory");
    }
    @Test void sessionTimeoutCannotOverflowContainerSecondsAndDisableExpiry() {
        var overflow = new MockEnvironment().withProperty("server.servlet.session.timeout", "2147483648s");
        assertThatThrownBy(() -> new SecurityConfigurationGuard(overflow).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("container seconds");
        for (String timeout : new String[]{"60s", "20m", "2147483647s"}) {
            var environment = new MockEnvironment().withProperty("server.servlet.session.timeout", timeout);
            assertThatCode(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet()).doesNotThrowAnyException();
        }
    }
    @Test void managementEndpointsAreRefusedUnlessTheyAreOnlyMetricsOnTheirOwnLoopbackPort() {
        String port = "management.server.port", address = "management.server.address", exposed = "management.endpoints.web.exposure.include";
        for (String[] change : new String[][]{{address, "0.0.0.0"}, {address, ""}, {address, "192.0.2.1"}, {port, "28080"},
                {exposed, "*"}, {exposed, "prometheus,health"}, {exposed, "health"}, {exposed, ""},
                {"kaipay.metrics.enabled", "false"}, {"kaipay.metrics.enabled", ""}}) {
            var environment = metrics();
            environment.setProperty(change[0], change[1]);
            assertThatThrownBy(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet())
                    .as(String.join("=", change)).isInstanceOf(IllegalStateException.class);
        }
        var indexed = new MockEnvironment().withProperty("kaipay.metrics.enabled", "true")
                .withProperty(port, "28090").withProperty(address, "127.0.0.1")
                .withProperty(exposed + "[0]", "prometheus").withProperty(exposed + "[1]", "env");
        assertThatThrownBy(() -> new SecurityConfigurationGuard(indexed).afterPropertiesSet()).isInstanceOf(IllegalStateException.class);
        assertThatCode(() -> new SecurityConfigurationGuard(metrics()).afterPropertiesSet()).doesNotThrowAnyException();
        var off = new MockEnvironment().withProperty(port, "-1");
        assertThatCode(() -> new SecurityConfigurationGuard(off).afterPropertiesSet()).doesNotThrowAnyException();
    }
    private static MockEnvironment metrics() {
        return new MockEnvironment().withProperty("kaipay.metrics.enabled", "true")
                .withProperty("server.port", "28080").withProperty("management.server.port", "28090")
                .withProperty("management.server.address", "127.0.0.1")
                .withProperty("management.endpoints.web.exposure.include", "prometheus");
    }
    @Test void formParameterParsingCannotBeUnboundedOrExceedLoginResourceCap() {
        for (String size : new String[]{"0B", "-1B", "9KB", "2097152B"}) {
            var environment = new MockEnvironment().withProperty("server.tomcat.max-http-form-post-size", size);
            assertThatThrownBy(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet())
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("8KB");
        }
        var bounded = new MockEnvironment().withProperty("server.tomcat.max-http-form-post-size", "8KB");
        assertThatCode(() -> new SecurityConfigurationGuard(bounded).afterPropertiesSet()).doesNotThrowAnyException();
    }
    @Test void theTrustedProxyMustBeOneExactAddress() {
        for (String proxy : new String[]{"", "127.0.0.1", "::1", "192.0.2.10"}) {
            var environment = new MockEnvironment().withProperty("kaipay.security.trusted-proxy", proxy);
            assertThatCode(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet()).as(proxy).doesNotThrowAnyException();
        }
        for (String proxy : new String[]{"localhost", "proxy.example", "192.0.2.0/24", "192.0.2.1,192.0.2.2", "*", "0.0.0.0", "::", "224.0.0.1"}) {
            var environment = new MockEnvironment().withProperty("kaipay.security.trusted-proxy", proxy);
            assertThatThrownBy(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet()).as(proxy)
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("proxy");
        }
        var local = new MockEnvironment().withProperty("server.address", "127.0.0.1").withProperty("kaipay.security.trusted-proxy", "192.0.2.10");
        local.setActiveProfiles("local");
        assertThatThrownBy(() -> new SecurityConfigurationGuard(local).afterPropertiesSet()).isInstanceOf(IllegalStateException.class);
    }
    @Test void sharedStateNeedsALoopbackRedisWithAUserAndAPassword() {
        String prefix = "kaipay.shared-state.";
        for (String[] change : new String[][]{{}, {prefix + "mode", "none"}, {prefix + "redis.host", "::1"}}) {
            assertThatCode(() -> new SecurityConfigurationGuard(shared(change)).afterPropertiesSet()).doesNotThrowAnyException();
        }
        for (String[] change : new String[][]{{prefix + "mode", "Redis"}, {prefix + "mode", ""}, {prefix + "redis.host", "redis.example"},
                {prefix + "redis.host", "0.0.0.0"}, {prefix + "redis.host", ""}, {prefix + "redis.username", ""}, {prefix + "redis.password", " "},
                {"spring.session.timeout", "30m"}}) {
            assertThatThrownBy(() -> new SecurityConfigurationGuard(shared(change)).afterPropertiesSet()).as(String.join("=", change))
                    .isInstanceOf(IllegalStateException.class);
        }
    }
    private static MockEnvironment shared(String... change) {
        var environment = new MockEnvironment().withProperty("kaipay.shared-state.mode", "redis")
                .withProperty("kaipay.shared-state.redis.host", "127.0.0.1").withProperty("kaipay.shared-state.redis.username", "kaipay")
                .withProperty("kaipay.shared-state.redis.password", "test-only");
        if (change.length == 2) environment.setProperty(change[0], change[1]);
        return environment;
    }
    @Test void theDemoModeRunsAlone() {
        var alone = new MockEnvironment().withProperty("kaipay.demo.enabled", "true");
        assertThatCode(() -> new SecurityConfigurationGuard(alone).afterPropertiesSet()).doesNotThrowAnyException();
        for (String[] setting : new String[][]{{"kaipay.integrations.enabled", "true"}, {"kaipay.integrations.merchant-managed", "true"},
                {"kaipay.checkout.page-origin", "http://localhost:28081"}, {"kaipay.webhooks.mode", "local-demo"}, {"kaipay.shared-state.mode", "redis"}}) {
            var environment = new MockEnvironment().withProperty("kaipay.demo.enabled", "true").withProperty(setting[0], setting[1])
                    .withProperty("kaipay.shared-state.redis.host", "127.0.0.1").withProperty("kaipay.shared-state.redis.username", "kaipay")
                    .withProperty("kaipay.shared-state.redis.password", "fixture");
            assertThatThrownBy(() -> new SecurityConfigurationGuard(environment).afterPropertiesSet()).as(setting[0])
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("demo mode");
        }
    }
}
