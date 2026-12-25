package com.lky.kaipay;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate
@ActiveProfiles({"test", "local"})
public abstract class AbstractPostgresIntegrationTest {

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.boot.resttestclient.TestRestTemplate securityHttp;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.jdbc.core.JdbcTemplate securityJdbc;
    @org.springframework.beans.factory.annotation.Autowired
    private com.fasterxml.jackson.databind.ObjectMapper securityMapper;

    protected com.lky.kaipay.security.SecurityHttpFixtures security() {
        return new com.lky.kaipay.security.SecurityHttpFixtures(securityHttp, securityJdbc, securityMapper);
    }

    @org.junit.jupiter.api.BeforeEach
    void clearIdentityFixtures() {
        // Callbacks, return addresses, keys, applications and invitations restrict the deletion of their users and merchant.
        securityJdbc.update("DELETE FROM merchant_webhook_tests");
        securityJdbc.update("DELETE FROM merchant_webhook_requests");
        securityJdbc.update("DELETE FROM merchant_return_urls");
        securityJdbc.update("DELETE FROM integration_checkouts");
        securityJdbc.update("DELETE FROM merchant_integration_keys");
        securityJdbc.update("DELETE FROM merchant_integrations");
        securityJdbc.update("DELETE FROM merchant_user_invitations");
        securityJdbc.update("DELETE FROM merchant_application_events");
        securityJdbc.update("DELETE FROM merchant_applications");
        securityJdbc.update("DELETE FROM demo_users");
        // Test-only fixture cleanup; runtime has no durable simulator reset API.
        securityJdbc.update("DELETE FROM simulated_authorization_operations");
        // Payout rows reference journals and merchants that other test classes delete.
        securityJdbc.update("DELETE FROM payout_items");
        securityJdbc.update("DELETE FROM payouts");
        // Notes about events that were sent again restrict the deletion of outbox rows.
        securityJdbc.update("DELETE FROM payment_event_resends");
        // Status events restrict merchant deletion too.
        securityJdbc.update("DELETE FROM merchant_status_events");
    }

    protected static final PostgreSQLContainer postgres;

    @Container
    protected static final KafkaContainer KAFKA_CONTAINER;

    static {
        postgres = new PostgreSQLContainer("postgres:16-alpine")
                .withDatabaseName("kaipay_test")
                .withUsername("test_user")
                .withPassword("test_password");
        postgres.start();

        KAFKA_CONTAINER = new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"));
        KAFKA_CONTAINER.start();
    }

    @DynamicPropertySource
    static void configureDatabaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.datasource.driver-class-name", postgres::getDriverClassName);
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("spring.kafka.bootstrap-servers", KAFKA_CONTAINER::getBootstrapServers);
        registry.add("kaipay.outbox.poll-interval-ms", () -> 3600000);
    }
}
