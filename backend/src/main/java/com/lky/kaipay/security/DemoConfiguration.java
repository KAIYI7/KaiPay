package com.lky.kaipay.security;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.time.Duration;

/** Only for the public demo server. Without kaipay.demo.enabled nothing of it exists, and its route is refused like any unknown one. */
@Configuration
@ConditionalOnBooleanProperty("kaipay.demo.enabled")
class DemoConfiguration {
    @Bean DemoSandboxes demoSandboxes(Environment environment) {
        return new DemoSandboxes(new DemoSandboxes.Limits(
                limit(environment, "active"), limit(environment, "active-per-visitor"),
                limit(environment, "starts-per-hour"), limit(environment, "starts-per-hour-in-total"),
                limit(environment, "actions"),
                // The session would end then anyway.
                duration(environment, "server.servlet.session.timeout"),
                duration(environment, "kaipay.demo.lifetime")));
    }

    private static int limit(Environment environment, String name) {
        return environment.getRequiredProperty("kaipay.demo." + name, Integer.class);
    }

    private static Duration duration(Environment environment, String name) {
        return DurationStyle.detectAndParse(environment.getRequiredProperty(name));
    }
}
