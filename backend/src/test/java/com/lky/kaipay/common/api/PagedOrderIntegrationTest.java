package com.lky.kaipay.common.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.customer.domain.Customer;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.payout.AbstractPayoutIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Rows with equal values have no order of their own, so PostgreSQL may order them differently for each page. */
class PagedOrderIntegrationTest extends AbstractPayoutIntegrationTest {
    private static final int ROWS = 60;

    @Autowired private TestRestTemplate http;
    @Autowired private ObjectMapper mapper;

    private HttpHeaders merchantUser;
    private HttpHeaders administrator;
    private UUID payment;

    /** Sixty payments, journals, outbox events and dead letters, alike in everything but their keys. */
    @BeforeEach
    void rows() {
        Merchant merchant = merchant("Paged order");
        Customer customer = customerRepository.save(Customer.builder().merchant(merchant)
                .email(UUID.randomUUID() + "@example.com").fullName("Paged Order").build());
        jdbc.update("""
                INSERT INTO payments (merchant_id, customer_id, amount_cents, currency, status, idempotency_key, created_at, updated_at)
                SELECT ?, ?, 5000, 'MYR', 'DECLINED', 'paged-' || n, now(), now() FROM generate_series(1, ?) n""",
                merchant.getId(), customer.getId(), ROWS);
        jdbc.update("""
                INSERT INTO journals (journal_number, merchant_id, source_type, source_id, description, posted_at)
                SELECT 'PAGED-' || n, ?, 'PAYMENT_CAPTURE', 'paged-' || n, 'Paged order', now() FROM generate_series(1, ?) n""",
                merchant.getId(), ROWS);
        jdbc.update("""
                INSERT INTO payment_events_outbox (aggregate_type, aggregate_id, event_type, payload, status, created_at)
                SELECT 'PAYMENT', 'paged-' || n, 'PaymentCreatedEvent', '{}', 'PUBLISHED', now() FROM generate_series(1, ?) n""", ROWS);
        payment = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO dead_letter_events (original_topic, original_partition, original_offset, payment_id, exception_class, payload, created_at)
                SELECT 'paged', 0, n, ?, 'Paged', '{}', now() FROM generate_series(1, ?) n""", payment, ROWS);
        merchantUser = security().merchantHeaders(merchant.getId());
        administrator = security().adminHeaders();
    }

    @AfterEach
    void deleteDeadLetters() {
        jdbc.update("DELETE FROM dead_letter_events WHERE payment_id = ?", payment);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/payments?sortBy=createdAt", "/v1/payments?sortBy=updatedAt", "/v1/payments?sortBy=amountCents",
            "/v1/payments?sortBy=status", "/v1/payments?status=DECLINED", "/v1/ledger/journals?sortBy=postedAt"})
    void sortedRowsWithEqualValuesAreEachOnOnePage(String list) throws Exception {
        List<String> descending = pages(list + "&direction=desc", merchantUser);

        assertThat(descending).hasSize(ROWS).doesNotHaveDuplicates();
        assertThat(pages(list + "&direction=asc", merchantUser)).containsExactlyElementsOf(descending.reversed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/events/outbox?status=PUBLISHED", "/v1/events/dlt?paymentId="})
    void eventsOfTheSameMomentAreEachOnOnePage(String list) throws Exception {
        assertThat(pages(list.endsWith("=") ? list + payment : list, administrator)).hasSize(ROWS).doesNotHaveDuplicates();
    }

    /** The ids of all rows, read page by page. */
    private List<String> pages(String list, HttpHeaders user) throws Exception {
        List<String> ids = new ArrayList<>();
        for (int page = 0; page * 7 < ROWS; page++) {
            var answer = http.exchange(list + "&size=7&page=" + page, HttpMethod.GET, new HttpEntity<>(user), String.class);
            assertThat(answer.getStatusCode().value()).as(answer.getBody()).isEqualTo(200);
            for (JsonNode row : mapper.readTree(answer.getBody()).path("data").path("content")) ids.add(row.path("id").asText());
        }
        return ids;
    }
}
