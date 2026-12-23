package com.lky.kaipay.common.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.config.MeterFilter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.context.support.WebApplicationContextUtils;

import javax.sql.DataSource;
import java.util.Set;

/** Opt-in metrics on their own loopback port; see application-metrics.yaml. Nothing here exists by default. */
@Configuration
@ConditionalOnProperty("kaipay.metrics.enabled")
class MetricsConfiguration {
    private static final Set<String> EXPORTED = Set.of("http.server.requests", "kaipay.authorization.duration",
            "kaipay.outbox.pending", "kaipay.outbox.oldest.age", "kaipay.outbox.quarantined", "kaipay.dead.letters",
            "kaipay.shared.state.failures",
            "kafka.consumer.fetch.manager.records.lag", "process.cpu.usage", "jvm.memory.used", "jvm.gc.pause");

    /** An explicit list, so that a library upgrade cannot start to export new names or labels unnoticed. */
    @Bean MeterFilter exportedMetrics() {
        return MeterFilter.denyUnless(id -> EXPORTED.contains(id.getName()) || id.getName().startsWith("hikaricp.connections"));
    }

    /**
     * Owns the whole management port. Without it the port would share the application's rules, whose default deny covers
     * the metrics but which also answer the sign-in and sign-out forms.
     */
    @Bean @Order(0)
    SecurityFilterChain managementSecurity(HttpSecurity http) throws Exception {
        http.securityMatcher(request -> WebServerApplicationContext.hasServerNamespace(
                        WebApplicationContextUtils.getWebApplicationContext(request.getServletContext()), "management"))
                .cors(cors -> cors.disable())
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .formLogin(login -> login.disable()).httpBasic(basic -> basic.disable()).logout(logout -> logout.disable())
                .authorizeHttpRequests(auth -> auth
                        // The exact path: EndpointRequest would also admit everything below it.
                        .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/actuator/prometheus")).permitAll()
                        .anyRequest().denyAll());
        return http.build();
    }

    @Bean BacklogMetrics backlogMetrics(DataSource dataSource, MeterRegistry registry) {
        return new BacklogMetrics(dataSource, registry);
    }

    @Bean(BacklogMetrics.SCHEDULER) ThreadPoolTaskScheduler metricsScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("metrics-");
        return scheduler;
    }
}
