package com.lky.kaipay.payment.consumer;

import com.lky.kaipay.common.observability.AuthorizationMetrics;
import com.lky.kaipay.common.observability.FailureDiagnostics;

import com.lky.kaipay.common.observability.CorrelationContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import com.lky.kaipay.common.exception.GatewayTimeoutException;
import com.lky.kaipay.common.exception.GatewayUnavailableException;
import com.lky.kaipay.common.exception.NonRetryableGatewayException;
import com.lky.kaipay.common.exception.AuthorizationPersistenceException;
import com.lky.kaipay.dlt.domain.DeadLetterEvent;
import com.lky.kaipay.dlt.repository.DeadLetterEventRepository;
import com.lky.kaipay.payment.service.AuthorizationDelivery;
import com.lky.kaipay.payment.service.AuthorizationRecoveryService;
import com.lky.kaipay.payment.service.acquirer.AcquirerAuthorizationResult;
import com.lky.kaipay.payment.service.acquirer.MockBankAcquirerClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.hibernate.TransactionException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.DltHandler;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.annotation.RetryableTopic;
import org.springframework.kafka.retrytopic.RetryTopicHeaders;
import org.springframework.kafka.retrytopic.SameIntervalTopicReuseStrategy;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.kafka.annotation.BackOff;
import org.springframework.stereotype.Component;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.ByteBuffer;
import java.sql.SQLException;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentProcessingConsumer {

    /** admin_shutdown, crash_shutdown and cannot_connect_now. */
    private static final Set<String> SERVER_ENDED_CONNECTION = Set.of("57P01", "57P02", "57P03");

    /** On a dead letter: how often its event was tried again. Four bytes, like Spring's own count of the attempts. */
    private static final String RETRIES_HEADER = "X-KaiPay-Retries";

    private final AuthorizationRecoveryService authorizationRecoveryService;
    private final MockBankAcquirerClient mockBankAcquirerClient;
    private final DeadLetterEventRepository deadLetterEventRepository;
    private final ObjectMapper objectMapper;
    private final AuthorizationMetrics authorizationMetrics;

    @Value("${spring.kafka.consumer.group-id:kaipay-payment-processor-group}")
    private String consumerGroup = "kaipay-payment-processor-group";

    @RetryableTopic(
            attempts = "3",
            backOff = @BackOff(delay = 1000, multiplier = 2.0),
            dltTopicSuffix = "-dlt",
            retryTopicSuffix = "-retry",
            sameIntervalTopicReuseStrategy = SameIntervalTopicReuseStrategy.SINGLE_TOPIC,
            autoCreateTopics = "true",
            include = {GatewayTimeoutException.class, GatewayUnavailableException.class, AuthorizationPersistenceException.class}
    )
    @KafkaListener(
            topics = "${kaipay.kafka.topics.payment-requests:kaipay.payment.requests}",
            groupId = "${spring.kafka.consumer.group-id:kaipay-payment-processor-group}"
    )
    @Transactional(propagation = Propagation.NEVER)
    public void processPaymentRequest(ConsumerRecord<String, String> record, Acknowledgment ack) {
        try (var ignored = CorrelationContext.open(CorrelationContext.normalizeKafka(record))) {
            try {
                JsonNode rootNode = objectMapper.readTree(record.value());
                JsonNode payloadNode = rootNode.has("payload") ? rootNode.get("payload") : rootNode;
                if (!payloadNode.has("paymentId")) {
                    throw new IllegalArgumentException("Unresolvable poison pill: missing paymentId");
                }

                UUID paymentId = UUID.fromString(payloadNode.get("paymentId").asText());
                String eventType = rootNode.has("eventType") ? rootNode.get("eventType").asText() : "PaymentInitiatedEvent";

                switch (eventType) {
                    case "PaymentCapturedEvent", "PaymentRefundedEvent" -> {
                        // State and accounting already committed in the synchronous capture/refund transaction.
                        // This authorization group owns no side effect or deduplication record for notifications.
                        log.info("Skipping lifecycle notification in authorization consumer: paymentId={}, eventType={}",
                                paymentId, eventType);
                        if (ack != null) ack.acknowledge();
                        return;
                    }
                    case "PaymentInitiatedEvent" -> { }
                    default -> throw new IllegalArgumentException("Unsupported payment event type: " + eventType);
                }

                AuthorizationDelivery delivery = AuthorizationDelivery.fromJson(rootNode);
                var prepared = authorizationRecoveryService.prepareAuthorization(delivery, consumerGroup);
                if (prepared.isEmpty()) {
                    if (ack != null) ack.acknowledge();
                    return;
                }
                // Tx1 is committed before the independently durable simulator operation.
                AcquirerAuthorizationResult authResult = mockBankAcquirerClient.authorize(prepared.get());
                // Recorded after the commit, and only by the delivery that changed the payment.
                authorizationRecoveryService.completeAuthorization(delivery, consumerGroup, authResult)
                        .ifPresent(done -> authorizationMetrics.completed(done.outcome(), done.paymentCreatedAt()));
                // Definitive rejection is durable together with FAILED+marker before diagnostic routing.
                if (authResult.isRejectedNoAcceptance()) {
                    throw new NonRetryableGatewayException("Simulated authorization rejected without acceptance");
                }

                if (ack != null) ack.acknowledge();
            } catch (TransientDataAccessException | DataAccessResourceFailureException
                     | CannotCreateTransactionException e) {
                log.warn("Authorization persistence failure at partition={}, offset={}: {}",
                        record.partition(), record.offset(), FailureDiagnostics.summary(e));
                throw new AuthorizationPersistenceException(e);
            } catch (TransactionSystemException e) {
                log.warn("Authorization transaction failure at partition={}, offset={}: {}",
                        record.partition(), record.offset(), FailureDiagnostics.summary(e));
                // Only a connection-class SQL failure establishes a potentially uncertain commit.
                if (connectionFailure(e)) throw new AuthorizationPersistenceException(e);
                throw e;
            } catch (GatewayTimeoutException | GatewayUnavailableException e) {
                log.warn("Transient gateway error at partition={}, offset={}: {}", record.partition(), record.offset(), FailureDiagnostics.summary(e));
                throw e; // Rethrow to trigger @RetryableTopic
            } catch (NonRetryableGatewayException e) {
                log.error("Non-retryable gateway error at partition={}, offset={}: {}", record.partition(), record.offset(), FailureDiagnostics.summary(e));
                throw e;
            } catch (Exception e) {
                // A broken connection can also surface as JpaSystemException, above all when the rollback fails on it too.
                if (connectionFailure(e)) {
                    log.warn("Authorization connection failure at partition={}, offset={}: {}",
                            record.partition(), record.offset(), FailureDiagnostics.summary(e));
                    throw new AuthorizationPersistenceException(e);
                }
                log.error("Fatal event processing error at partition={}, offset={}: {}", record.partition(), record.offset(), FailureDiagnostics.summary(e));
                throw new RuntimeException("Fatal payment event processing failed", e);
            }
        }
    }

    @DltHandler
    public void handleDltMessage(
            ConsumerRecord<String, String> record,
            @Header(value = KafkaHeaders.EXCEPTION_FQCN, required = false) String exceptionFqcn,
            @Header(value = KafkaHeaders.EXCEPTION_CAUSE_FQCN, required = false) String exceptionCauseFqcn,
            @Header(value = KafkaHeaders.EXCEPTION_MESSAGE, required = false) String exceptionMessage,
            Acknowledgment ack
    ) {
        String correlationId = CorrelationContext.normalizeKafka(record);
        try (var ignored = CorrelationContext.open(correlationId)) {
            log.error("Handling Dead Letter message from topic={}, partition={}, offset={}",
                    record.topic(), record.partition(), record.offset());
            int retries = retriesOfDeadLetter(record);

            String resolvedExceptionClass = (exceptionCauseFqcn != null && !exceptionCauseFqcn.isBlank())
                    ? exceptionCauseFqcn
                    : (exceptionFqcn != null ? exceptionFqcn : "UnknownException");

            UUID paymentId = null;
            UUID eventId = null;
            try {
                JsonNode rootNode = objectMapper.readTree(record.value());
                if (rootNode.has("eventId")) {
                    eventId = UUID.fromString(rootNode.get("eventId").asText());
                }
                JsonNode payloadNode = rootNode.has("payload") ? rootNode.get("payload") : rootNode;
                if (payloadNode.has("paymentId")) {
                    paymentId = UUID.fromString(payloadNode.get("paymentId").asText());
                }
            } catch (Exception parseEx) {
                log.warn("Could not parse payload for DLT message: {}", FailureDiagnostics.summary(parseEx));
            }

            String rawPayload = record.value();
            String jsonPayload = rawPayload;
            try {
                objectMapper.readTree(rawPayload);
            } catch (Exception e) {
                jsonPayload = asJsonText(rawPayload);
            }

            java.util.Map<String, Object> headersMap = new java.util.HashMap<>();
            if (record.headers() != null) {
                for (org.apache.kafka.common.header.Header h : record.headers()) {
                    if (CorrelationContext.HEADER_NAME.equals(h.key())) continue;
                    if (h.value() != null) {
                        String name = withoutNul(h.key());
                        byte[] val = h.value();
                        if (val.length == 4) {
                            try {
                                headersMap.put(name, java.nio.ByteBuffer.wrap(val).getInt());
                            } catch (Exception e) {
                                headersMap.put(name, new String(val, java.nio.charset.StandardCharsets.UTF_8).replace("\u0000", ""));
                            }
                        } else if (val.length == 8) {
                            try {
                                headersMap.put(name, java.nio.ByteBuffer.wrap(val).getLong());
                            } catch (Exception e) {
                                headersMap.put(name, new String(val, java.nio.charset.StandardCharsets.UTF_8).replace("\u0000", ""));
                            }
                        } else {
                            String strVal = new String(val, java.nio.charset.StandardCharsets.UTF_8).replace("\u0000", "");
                            headersMap.put(name, strVal);
                        }
                    }
                }
            }

            // This text header must never pass through the generic 4/8-byte numeric decoder.
            headersMap.put(CorrelationContext.HEADER_NAME, correlationId);

            var letter = DeadLetterEvent.builder()
                    .originalTopic(record.topic())
                    .originalPartition(record.partition())
                    .originalOffset(record.offset())
                    .eventId(eventId)
                    .paymentId(paymentId)
                    .exceptionClass(resolvedExceptionClass)
                    .failureMessage(exceptionMessage != null ? withoutNul(exceptionMessage) : "DLT routed")
                    .retryCount(retries)
                    .payload(jsonPayload)
                    .headers(headersMap);
            try {
                DeadLetterEvent dltEvent = letter.build();
                try {
                    deadLetterEventRepository.save(dltEvent);
                } catch (DataIntegrityViolationException refused) {
                    // PostgreSQL refuses some messages that Jackson reads: an empty one, text behind the JSON, an escaped
                    // NUL character. As text it takes them. Unsaved, one would hold up the dead letters behind it.
                    dltEvent = letter.payload(asJsonText(rawPayload)).build();
                    deadLetterEventRepository.save(dltEvent);
                }
                log.info("Saved dead letter event record with id {}", dltEvent.getId());
            } catch (Exception e) {
                log.error("Failed to persist dead letter event record: {}", FailureDiagnostics.summary(e));
                throw e;
            }

            if (ack != null) ack.acknowledge();
        }
    }

    /** The whole message as one JSON string. */
    private static String asJsonText(String message) {
        return message == null ? "null" : TextNode.valueOf(withoutNul(message)).toString();
    }

    /** PostgreSQL stores no NUL character, neither in text nor in JSON. The replacement character shows where one was. */
    private static String withoutNul(String text) {
        return text.replace('\u0000', '\uFFFD');
    }

    /**
     * Spring's header has the number of the next attempt: 4 after three failed ones, 2 after the first. If a dead letter
     * can't be saved, Spring sends it to this topic again and counts that too. So the first arrival notes the retries
     * on the record, and later arrivals read the note.
     */
    private static int retriesOfDeadLetter(ConsumerRecord<?, ?> record) {
        Integer noted = intHeader(record, RETRIES_HEADER);
        if (noted != null) return noted;
        Integer nextAttempt = intHeader(record, RetryTopicHeaders.DEFAULT_HEADER_ATTEMPTS);
        int retries = nextAttempt == null ? 0 : Math.max(0, nextAttempt - 2);
        record.headers().add(RETRIES_HEADER, ByteBuffer.allocate(Integer.BYTES).putInt(retries).array());
        return retries;
    }

    private static Integer intHeader(ConsumerRecord<?, ?> record, String name) {
        var header = record.headers().lastHeader(name);
        return header == null || header.value() == null || header.value().length != Integer.BYTES
                ? null : ByteBuffer.wrap(header.value()).getInt();
    }

    private static boolean connectionFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null
                    && (sql.getSQLState().startsWith("08") || SERVER_ENDED_CONNECTION.contains(sql.getSQLState()))) return true;
            // Hikari closes a connection that it takes for broken at once. The rollback then fails without an SQLSTATE,
            // and Spring reports only that. PostgreSQL's own errors always have one. Hikari also gives up a connection
            // after 0A000 (feature not supported), which looks the same here and is retried too.
            if (cause instanceof TransactionException && cause.getCause() instanceof SQLException sql
                    && sql.getSQLState() == null) return true;
        }
        return false;
    }
}
