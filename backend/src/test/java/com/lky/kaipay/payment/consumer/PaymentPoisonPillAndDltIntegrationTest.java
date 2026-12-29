package com.lky.kaipay.payment.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.AbstractPostgresIntegrationTest;
import com.lky.kaipay.common.event.EventEnvelope;
import com.lky.kaipay.customer.domain.Customer;
import com.lky.kaipay.customer.repository.CustomerRepository;
import com.lky.kaipay.dlt.domain.DeadLetterEvent;
import com.lky.kaipay.dlt.repository.DeadLetterEventRepository;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.merchant.domain.MerchantStatus;
import com.lky.kaipay.merchant.repository.MerchantRepository;
import com.lky.kaipay.payment.api.dto.CreatePaymentRequest;
import com.lky.kaipay.payment.api.dto.PaymentResponse;
import com.lky.kaipay.payment.domain.Payment;
import com.lky.kaipay.payment.domain.PaymentStatus;
import com.lky.kaipay.payment.domain.event.PaymentInitiatedEvent;
import com.lky.kaipay.payment.repository.PaymentRepository;
import com.lky.kaipay.payment.service.PaymentService;
import com.lky.kaipay.payment.service.acquirer.MockBankAcquirerClient;
import lombok.SneakyThrows;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.retrytopic.RetryTopicHeaders;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Payment Poison Pill & DLT Integration Tests")
class PaymentPoisonPillAndDltIntegrationTest extends AbstractPostgresIntegrationTest {

    @Autowired
    private PaymentService paymentService;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired private com.lky.kaipay.consumer.repository.ConsumedEventRepository consumedEvents;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private MerchantRepository merchantRepository;

    @Autowired
    private CustomerRepository customerRepository;

    @Autowired
    private MockBankAcquirerClient mockBankAcquirerClient;

    @Autowired
    private DeadLetterEventRepository deadLetterEventRepository;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    private Merchant testMerchant;
    private Customer testCustomer;

    @BeforeEach
    void setUp() {
        deadLetterEventRepository.deleteAll();
        paymentRepository.deleteAll();
        customerRepository.deleteAll();
        merchantRepository.deleteAll();

        testMerchant = merchantRepository.save(
                Merchant.builder()
                        .name("DLT Test Merchant Corp")
                        .apiKeyHash("test_hash_" + UUID.randomUUID())
                        .status(MerchantStatus.ACTIVE)
                        .build()
        );

        testCustomer = customerRepository.save(
                Customer.builder()
                        .merchant(testMerchant)
                        .email("dlt-test@example.com")
                        .fullName("DLT Test User")
                        .build()
        );
    }

    @Test
    @DisplayName("Persistent timeout exhausts retries (3 attempts), preserves PROCESSING and routes to DLT")
    void testRetryExhaustion_PaymentRemainsProcessingAndRoutesToDlt() throws Exception {
        long amountCents = 777700L; // RM7,777.00 - persistent timeout
        String currency = "MYR";
        String idempotencyKey = "dlt-exhaustion-" + UUID.randomUUID();

        CreatePaymentRequest createPaymentRequest = CreatePaymentRequest.builder()
                .customerId(testCustomer.getId())
                .amountCents(amountCents)
                .currency(currency)
                .build();

        PaymentResponse response = paymentService.createPayment(testMerchant.getId(), idempotencyKey, createPaymentRequest);
        UUID paymentId = response.getId();

        Payment initialPayment = paymentRepository.findById(paymentId).orElseThrow();
        assertThat(initialPayment.getStatus()).isEqualTo(PaymentStatus.CREATED);


        UUID eventId = UUID.randomUUID();
        PaymentInitiatedEvent initiatedEvent = PaymentInitiatedEvent.fromPayment(initialPayment);
        EventEnvelope<PaymentInitiatedEvent> envelope = EventEnvelope.<PaymentInitiatedEvent>builder()
                .eventId(eventId)
                .eventType("PaymentInitiatedEvent")
                .aggregateType("PAYMENT")
                .aggregateId(paymentId.toString())
                .merchantId(testMerchant.getId())
                .payload(initiatedEvent)
                .build();

        String payload = objectMapper.writeValueAsString(envelope);
        kafkaTemplate.send("kaipay.payment.requests", paymentId.toString(), payload).get();

        Awaitility.await()
                .atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(200))
                .untilAsserted(() -> {
                    assertThat(mockBankAcquirerClient.getEvaluationCount(paymentId)).isEqualTo(3);

                    Payment updatedPayment = paymentRepository.findById(paymentId).orElseThrow();
                    assertThat(updatedPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
                    assertThat(updatedPayment.getFailureCode()).isNull();
                    assertThat(updatedPayment.getGatewayReference()).isNull();
                    assertThat(jdbc.queryForObject("select disposition from simulated_authorization_operations where payment_id = ?", String.class, paymentId)).isEqualTo("UNRESOLVED");
                    assertThat(consumedEvents.findByPaymentIdOrderByProcessedAtAsc(paymentId)).isEmpty();

                    List<DeadLetterEvent> dltEvents = deadLetterEventRepository.findByPaymentIdOrderByCreatedAtDesc(paymentId);
                    assertThat(dltEvents).hasSize(1);
                    assertThat(dltEvents.get(0).getExceptionClass()).contains("GatewayTimeoutException");
                    assertThat(dltEvents.get(0).getRetryCount()).as("retries after the first attempt").isEqualTo(2);
                });
    }

    @Test
    @DisplayName("Unresolvable poison pill routes directly to DLT without payment update")
    void testPoisonPill_UnresolvableIdentity_RoutesDirectlyToDltWithoutPaymentUpdate() throws Exception {
        String poisonPillPayload = "invalid-poison-pill-payload-no-json";
        String messageKey = "unresolvable-key-" + UUID.randomUUID();

        kafkaTemplate.send("kaipay.payment.requests", messageKey, poisonPillPayload).get();

        Awaitility.await()
                .atMost(Duration.ofSeconds(10))
                .pollInterval(Duration.ofMillis(200))
                .untilAsserted(() -> {
                    List<DeadLetterEvent> allDltEvents = deadLetterEventRepository.findAll();
                    assertThat(allDltEvents).anySatisfy(event -> {
                        assertThat(event.getPaymentId()).isNull();
                        assertThat(event.getPayload()).contains("invalid-poison-pill");
                    });
                });
    }

    /** Jackson reads all of these but the first without an error. PostgreSQL accepts none of them as JSON. */
    static Stream<Arguments> messagesThatPostgresRefusesAsJson() {
        return Stream.of(
                Arguments.of("text with a NUL character", "no json\u0000at all", "no json\uFFFDat all"),
                Arguments.of("an escaped NUL character", "{\"paymentId\":\"" + UUID.randomUUID() + "\",\"eventType\":\"a\\u0000b\"}", null),
                Arguments.of("half a surrogate pair", "{\"eventType\":\"a\\ud800b\"}", null),
                Arguments.of("a number that is too large", "{\"amount\":1e999999}", null),
                Arguments.of("text behind the JSON", "{\"amount\":1} and more", null),
                Arguments.of("an empty message", "", null));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("messagesThatPostgresRefusesAsJson")
    @DisplayName("A message that PostgreSQL refuses as JSON is saved at once as text, and does not hold up the next one")
    void aMessageThatPostgresRefusesAsJsonIsSavedAsText(String what, String message, String saved) {
        assertThatThrownBy(() -> jdbc.queryForObject("SELECT CAST(? AS jsonb)", String.class, message))
                .isInstanceOf(DataIntegrityViolationException.class);

        kafkaTemplate.send("kaipay.payment.requests", "refused-" + UUID.randomUUID(), message).join();

        String text = saved == null ? message : saved;
        Awaitility.await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                assertThat(deadLetterEventRepository.findAll()).filteredOn(this::textOf, text).singleElement()
                        .satisfies(letter -> {
                            assertThat(letter.getRetryCount()).isZero();
                            // Spring counts every arrival in the dead letter topic. Two is the first one.
                            assertThat(letter.getHeaders()).containsEntry(RetryTopicHeaders.DEFAULT_HEADER_ATTEMPTS, 2);
                        }));
    }

    @SneakyThrows
    private String textOf(DeadLetterEvent letter) {
        return objectMapper.readTree(letter.getPayload()).textValue();
    }

    @Test
    @DisplayName("Durable definitive no-acceptance finalizes FAILED and marker before direct DLT")
    void testPoisonPill_ResolvableIdentity_FatalError_MarksPaymentFailedAndRoutesToDlt() throws Exception {
        long amountCents = 666600L; // RM6,666.00 - non-retryable fatal error
        String currency = "MYR";
        String idempotencyKey = "fatal-error-" + UUID.randomUUID();

        CreatePaymentRequest createPaymentRequest = CreatePaymentRequest.builder()
                .customerId(testCustomer.getId())
                .amountCents(amountCents)
                .currency(currency)
                .build();

        PaymentResponse response = paymentService.createPayment(testMerchant.getId(), idempotencyKey, createPaymentRequest);
        UUID paymentId = response.getId();

        Payment initialPayment = paymentRepository.findById(paymentId).orElseThrow();
        assertThat(initialPayment.getStatus()).isEqualTo(PaymentStatus.CREATED);


        UUID eventId = UUID.randomUUID();
        PaymentInitiatedEvent initiatedEvent = PaymentInitiatedEvent.fromPayment(initialPayment);
        EventEnvelope<PaymentInitiatedEvent> envelope = EventEnvelope.<PaymentInitiatedEvent>builder()
                .eventId(eventId)
                .eventType("PaymentInitiatedEvent")
                .aggregateType("PAYMENT")
                .aggregateId(paymentId.toString())
                .merchantId(testMerchant.getId())
                .payload(initiatedEvent)
                .build();

        String payload = objectMapper.writeValueAsString(envelope);
        kafkaTemplate.send("kaipay.payment.requests", paymentId.toString(), payload).get();

        Awaitility.await()
                .atMost(Duration.ofSeconds(10))
                .pollInterval(Duration.ofMillis(200))
                .untilAsserted(() -> {
                    assertThat(mockBankAcquirerClient.getEvaluationCount(paymentId)).isEqualTo(1);

                    Payment updatedPayment = paymentRepository.findById(paymentId).orElseThrow();
                    assertThat(updatedPayment.getStatus()).isEqualTo(PaymentStatus.FAILED);
                    assertThat(updatedPayment.getFailureCode()).isEqualTo("SIMULATED_NO_ACCEPTANCE");
                    assertThat(jdbc.queryForObject("select disposition from simulated_authorization_operations where payment_id = ?", String.class, paymentId)).isEqualTo("REJECTED_NO_ACCEPTANCE");
                    assertThat(consumedEvents.findByPaymentIdOrderByProcessedAtAsc(paymentId)).singleElement().satisfies(marker -> assertThat(marker.getStatus()).isEqualTo("FAILED"));

                    List<DeadLetterEvent> dltEvents = deadLetterEventRepository.findByPaymentIdOrderByCreatedAtDesc(paymentId);
                    assertThat(dltEvents).hasSize(1);
                    assertThat(dltEvents.get(0).getExceptionClass()).contains("NonRetryableGatewayException");
                    assertThat(dltEvents.get(0).getRetryCount()).as("rejected at the first attempt").isZero();
                });
    }
}
