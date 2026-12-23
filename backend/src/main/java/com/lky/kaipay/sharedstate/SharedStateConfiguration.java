package com.lky.kaipay.sharedstate;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.Delay;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.session.autoconfigure.SessionTimeout;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.session.MapSession;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.session.config.annotation.web.http.EnableSpringHttpSession;
import org.springframework.session.data.redis.RedisSessionMapper;
import org.springframework.session.data.redis.RedisSessionRepository;
import org.springframework.session.web.http.SessionRepositoryFilter;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Sessions and limits that several instances share. Off by default: then nothing here exists, Tomcat holds the sessions
 * and each instance counts for itself. Payments, idempotency and roles never depend on Redis.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "kaipay.shared-state.mode", havingValue = "redis")
@EnableSpringHttpSession
class SharedStateConfiguration {
    /** Lettuce's own defaults are a minute for a command and half a minute between attempts to connect again. */
    private static final Duration TIMEOUT = Duration.ofMillis(500);
    private static final Duration LONGEST_RECONNECT_DELAY = Duration.ofSeconds(2);

    @Bean(destroyMethod = "shutdown") ClientResources redisResources() {
        return ClientResources.builder().reconnectDelay(
                Delay.exponential(Duration.ofMillis(100), LONGEST_RECONNECT_DELAY, 2, TimeUnit.MILLISECONDS)).build();
    }

    /** Connects on first use, so KaiPay also starts, and processes payments, while Redis is down. */
    @Bean LettuceConnectionFactory redisConnections(ClientResources resources,
            @Value("${kaipay.shared-state.redis.host}") String host, @Value("${kaipay.shared-state.redis.port}") int port,
            @Value("${kaipay.shared-state.redis.username}") String username,
            @Value("${kaipay.shared-state.redis.password}") String password) {
        var server = new RedisStandaloneConfiguration(host, port);
        server.setUsername(username);
        server.setPassword(password);
        var options = ClientOptions.builder()
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .socketOptions(SocketOptions.builder().connectTimeout(TIMEOUT).build())
                .timeoutOptions(TimeoutOptions.enabled()).build();
        return new LettuceConnectionFactory(server, LettuceClientConfiguration.builder().clientResources(resources)
                .clientOptions(options).commandTimeout(TIMEOUT).shutdownTimeout(Duration.ZERO).build());
    }

    @Bean RedisAccess redisAccess(MeterRegistry registry) { return new RedisAccess(registry, System::nanoTime); }

    @Bean SessionRepository<?> sharedSessions(LettuceConnectionFactory connections, RedisAccess access, SessionTimeout timeout) {
        var template = new RedisTemplate<String, Object>();
        template.setConnectionFactory(connections);
        template.setKeySerializer(RedisSerializer.string());
        template.setHashKeySerializer(RedisSerializer.string());
        template.setHashValueSerializer(new SessionValues());
        template.afterPropertiesSet();
        var sessions = new RedisSessionRepository(template);
        sessions.setRedisKeyNamespace("kaipay");
        // Boot sets this only in the auto-configuration that is left out here. The repository's own default is 30 minutes.
        sessions.setDefaultMaxInactiveInterval(timeout.getTimeout());
        sessions.setRedisSessionMapper(SharedStateConfiguration::complete);
        return guarded(sessions, access);
    }

    @Bean SharedLimits redisLimits(LettuceConnectionFactory connections, RedisAccess access) {
        return new RedisLimits(new StringRedisTemplate(connections), access);
    }

    @Bean FilterRegistrationBean<SharedStateOutageFilter> sharedStateOutageFilter(ObjectMapper mapper) {
        var registration = new FilterRegistrationBean<>(new SharedStateOutageFilter(mapper));
        registration.setOrder(SessionRepositoryFilter.DEFAULT_ORDER - 1);
        return registration;
    }

    /** A request that ends while another one signs out can leave a few fields behind. They are not a session. */
    private static MapSession complete(String id, Map<String, Object> fields) {
        try {
            return new RedisSessionMapper().apply(id, fields);
        } catch (IllegalStateException | ClassCastException incomplete) {
            return null;
        }
    }

    private static <S extends Session> SessionRepository<?> guarded(SessionRepository<S> sessions, RedisAccess access) {
        return new SharedSessions<>(sessions, access);
    }
}
