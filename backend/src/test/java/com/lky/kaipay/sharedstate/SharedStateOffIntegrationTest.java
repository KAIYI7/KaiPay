package com.lky.kaipay.sharedstate;

import com.lky.kaipay.AbstractPostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.session.SessionRepository;
import org.springframework.session.web.http.SessionRepositoryFilter;

import static org.assertj.core.api.Assertions.assertThat;

/** The default: the libraries are present, but nothing uses them. */
class SharedStateOffIntegrationTest extends AbstractPostgresIntegrationTest {
    @Autowired private ApplicationContext context;

    @Test void nothingOfRedisExists() {
        for (Class<?> type : new Class<?>[]{SessionRepository.class, SessionRepositoryFilter.class, RedisConnectionFactory.class,
                SharedLimits.class, SharedStateOutageFilter.class}) {
            assertThat(context.getBeanNamesForType(type)).as(type.getSimpleName()).isEmpty();
        }
    }
}
