package com.lky.kaipay.common.observability;

import com.lky.kaipay.AbstractPostgresIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.context.ApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

/** The default configuration, which every other suite uses too. */
class MetricsOffIntegrationTest extends AbstractPostgresIntegrationTest {
    @Autowired private ApplicationContext context;
    @Autowired private TestRestTemplate http;

    @Test void nothingIsOpenedSampledOrExportedByDefault() {
        assertThat(context.getEnvironment().getProperty("local.management.port")).isNull();
        assertThat(context.getBeansOfType(MetricsConfiguration.class)).isEmpty();
        assertThat(context.getBeansOfType(BacklogMetrics.class)).isEmpty();
        assertThat(context.getBeansOfType(MeterRegistry.class).values()).singleElement()
                .isInstanceOfSatisfying(CompositeMeterRegistry.class, registry -> assertThat(registry.getRegistries()).isEmpty());
        for (String path : new String[]{"/actuator", "/actuator/health", "/actuator/prometheus"}) {
            assertThat(http.getForEntity(path, String.class).getStatusCode().value()).as(path).isEqualTo(401);
        }
    }
}
