package com.lky.kaipay.merchant;

import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.integration.IntegrationPaymentStore;
import com.lky.kaipay.integration.IntegrationProperties;
import com.lky.kaipay.merchant.domain.MerchantStatus;
import com.lky.kaipay.merchant.service.MerchantLifecycleService;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.Attribution;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.ChangeResult;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.MerchantRef;
import com.lky.kaipay.payment.api.dto.CreatePaymentRequest;
import com.lky.kaipay.payout.AbstractPayoutIntegrationTest;
import com.lky.kaipay.payout.service.PayoutService.CreateResult;
import com.lky.kaipay.security.DemoIdentityStore;
import com.lky.kaipay.webhook.delivery.WebhookDeliveryStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.lky.kaipay.merchant.domain.MerchantStatus.ACTIVE;
import static com.lky.kaipay.merchant.domain.MerchantStatus.SUSPENDED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A merchant created by the lifecycle service can transact, stops at every status gate, and resumes. */
class MerchantStatusGatesIntegrationTest extends AbstractPayoutIntegrationTest {

    private static final String PREFIX = "Gate test ";
    private static final Attribution BY = new Attribution("operator_fixture", "TEST");

    @Autowired private MerchantLifecycleService lifecycle;
    @Autowired private DemoIdentityStore identities;
    @Autowired private IntegrationPaymentStore integrations;
    @Autowired private WebhookDeliveryStore deliveries;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private TestRestTemplate http;

    @Override
    protected void cleanup() {
        super.cleanup();
        String mine = "(SELECT id FROM merchants WHERE name LIKE '" + PREFIX + "%')";
        jdbc.update("UPDATE merchant_webhook_deliveries SET state='CANCELLED',current_attempt_id=NULL,claim_deadline=NULL,"
                + "next_attempt_at=NULL,delivered_at=NULL WHERE merchant_id IN " + mine);
        jdbc.update("DELETE FROM merchant_webhook_attempts WHERE delivery_id IN "
                + "(SELECT id FROM merchant_webhook_deliveries WHERE merchant_id IN " + mine + ")");
        for (String table : List.of("merchant_webhook_deliveries", "merchant_webhook_endpoints", "demo_merchant_memberships",
                "idempotency_records", "payments", "merchant_status_events", "customers")) {
            jdbc.update("DELETE FROM " + table + " WHERE merchant_id IN " + mine);
        }
        jdbc.update("DELETE FROM merchants WHERE name LIKE '" + PREFIX + "%'");
    }

    private MerchantRef newMerchant() {
        return lifecycle.create(PREFIX + UUID.randomUUID(), BY);
    }

    private void change(MerchantRef merchant, MerchantStatus from, MerchantStatus to) {
        assertThat(lifecycle.changeStatus(merchant.merchantId(), from, to, BY).result()).isEqualTo(ChangeResult.CHANGED);
    }

    private static CreatePaymentRequest paymentFor(MerchantRef merchant) {
        return CreatePaymentRequest.builder().amountCents(1_000L).currency("MYR").customerId(merchant.customerId()).build();
    }

    private int postPayment(HttpHeaders session, MerchantRef merchant) {
        HttpHeaders headers = new HttpHeaders();
        headers.addAll(session);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", "gate-" + UUID.randomUUID());
        return http.exchange("/v1/payments", HttpMethod.POST, new HttpEntity<>(paymentFor(merchant), headers), String.class)
                .getStatusCode().value();
    }

    private long payments(MerchantRef merchant) {
        return jdbc.queryForObject("SELECT count(*) FROM payments WHERE merchant_id = ?", Long.class, merchant.merchantId());
    }

    @ParameterizedTest
    @EnumSource(value = MerchantStatus.class, names = {"SUSPENDED", "INACTIVE"})
    void browserAndPaymentGatesCloseAndReopen(MerchantStatus stopped) {
        MerchantRef merchant = newMerchant();
        var account = security().provision("MERCHANT", true, merchant.merchantId());
        HttpHeaders session = security().login(account).headers();
        session.set("X-Merchant-Id", merchant.merchantId().toString());
        assertThat(postPayment(session, merchant)).as("first payment of a new merchant").isEqualTo(201);

        change(merchant, ACTIVE, stopped);
        assertThat(postPayment(session, merchant)).as("the open session loses the merchant").isEqualTo(403);
        assertThat(identities.memberships(account.id())).isEmpty();
        assertThatThrownBy(() -> paymentService.createPayment(merchant.merchantId(), "gate-direct-" + UUID.randomUUID(),
                paymentFor(merchant))).isInstanceOf(InvalidRequestException.class).hasMessageContaining("not active");

        change(merchant, stopped, ACTIVE);
        assertThat(identities.memberships(account.id())).extracting(DemoIdentityStore.MerchantMembership::id)
                .containsExactly(merchant.merchantId());
        assertThat(postPayment(session, merchant)).isEqualTo(201);
        assertThat(payments(merchant)).isEqualTo(2);
    }

    @Test
    void theIntegrationGateClosesAndReopens() {
        MerchantRef merchant = newMerchant();
        var binding = new IntegrationProperties.Binding(UUID.randomUUID(), merchant.merchantId(), merchant.customerId(), true, List.of());
        assertThat(integrations.read(binding, UUID.randomUUID()).active()).isTrue();
        change(merchant, ACTIVE, SUSPENDED);
        assertThat(integrations.read(binding, UUID.randomUUID()).active()).isFalse();
        change(merchant, SUSPENDED, ACTIVE);
        assertThat(integrations.read(binding, UUID.randomUUID()).active()).isTrue();
    }

    @Test
    void thePayoutHoldStartsAndEndsWithTheStatus() {
        MerchantRef merchant = newMerchant();
        capture(merchantRepository.findById(merchant.merchantId()).orElseThrow(), 10_000, T0.plusSeconds(10));
        Instant cutoff = T0.plusSeconds(100);
        change(merchant, ACTIVE, SUSPENDED);
        assertThat(payoutService.createForMerchant(merchant.merchantId(), cutoff).result()).isEqualTo(CreateResult.SKIPPED_NOT_ACTIVE);
        assertThat(liabilityBalance(merchant.merchantId())).isEqualTo(captureNet(10_000));
        change(merchant, SUSPENDED, ACTIVE);
        var paid = payoutService.createForMerchant(merchant.merchantId(), cutoff);
        assertThat(paid.result()).isEqualTo(CreateResult.CREATED);
        assertThat(paid.amountCents()).isEqualTo(captureNet(10_000));
        assertInvariants();
    }

    @Test
    void aSuspensionCancelsPendingWebhooksAndReactivationDoesNotReviveThem() {
        MerchantRef merchant = newMerchant();
        UUID endpoint = UUID.randomUUID();
        jdbc.update("INSERT INTO merchant_webhook_endpoints(id,merchant_id,url,hostname,path,pins,key_id,secret_ref,state,created_by,reason_code) "
                        + "VALUES (?,?,'https://receiver.example.test/hook','receiver.example.test','/hook',ARRAY['8.8.8.8'],?,?,'ACTIVE','synthetic-operator','TEST')",
                endpoint, merchant.merchantId(), UUID.randomUUID(), "fixture_" + endpoint.toString().replace("-", ""));
        Instant now = Instant.parse("2026-10-22T00:00:00Z");
        UUID before = delivery(merchant, endpoint, now);

        change(merchant, ACTIVE, SUSPENDED);
        assertThat(deliveries.claim(now)).isEmpty();
        assertThat(deliveryState(before)).isEqualTo("CANCELLED");

        change(merchant, SUSPENDED, ACTIVE);
        assertThat(deliveries.claim(now)).isEmpty();
        assertThat(deliveryState(before)).isEqualTo("CANCELLED");
        UUID after = delivery(merchant, endpoint, now);
        assertThat(deliveries.claim(now)).get().satisfies(claim -> assertThat(claim.id()).isEqualTo(after));
    }

    private UUID delivery(MerchantRef merchant, UUID endpoint, Instant at) {
        UUID payment = UUID.randomUUID();
        UUID id = UUID.randomUUID();
        UUID event = UUID.randomUUID();
        jdbc.update("INSERT INTO payments(id,merchant_id,customer_id,amount_cents,currency,status,idempotency_key) "
                + "VALUES (?,?,?,12345,'MYR','CAPTURED',?)", payment, merchant.merchantId(), merchant.customerId(), payment.toString());
        String payload = "{\"id\":\"" + event + "\",\"type\":\"payment.captured\",\"version\":1,\"merchant_id\":\"" + merchant.merchantId()
                + "\",\"data\":{\"payment_id\":\"" + payment + "\",\"amount_cents\":12345,\"currency\":\"MYR\",\"status\":\"CAPTURED\"}}";
        jdbc.update("INSERT INTO merchant_webhook_deliveries(id,event_id,merchant_id,endpoint_id,notification_key,event_type,event_version,"
                        + "payment_id,occurred_at,payload,next_attempt_at,expires_at) VALUES (?,?,?,?,'capture:'||?::text,'payment.captured',1,?,?,?,?,?)",
                id, event, merchant.merchantId(), endpoint, payment, payment, Timestamp.from(at),
                payload.getBytes(StandardCharsets.UTF_8), Timestamp.from(at), Timestamp.from(at.plus(Duration.ofHours(24))));
        return id;
    }

    private String deliveryState(UUID id) {
        return jdbc.queryForObject("SELECT state FROM merchant_webhook_deliveries WHERE id = ?", String.class, id);
    }

    /**
     * The status is checked without a lock: a payment that passes the check while a suspension is still uncommitted
     * goes through, and it is not made to wait. The next one is refused.
     */
    @Test
    void anUncommittedSuspensionNeitherBlocksNorStopsAPayment() {
        MerchantRef merchant = newMerchant();
        try (var pool = Executors.newSingleThreadExecutor()) {
            new TransactionTemplate(transactionManager).executeWithoutResult(open -> {
                change(merchant, ACTIVE, SUSPENDED);
                var payment = pool.submit(() -> paymentService.createPayment(merchant.merchantId(), "gate-open-" + UUID.randomUUID(),
                        paymentFor(merchant)));
                try {
                    assertThat(payment.get(15, TimeUnit.SECONDS).getId()).isNotNull();
                } catch (Exception failure) {
                    throw new AssertionError("The payment waited for the status change", failure);
                }
            });
        }
        assertThatThrownBy(() -> paymentService.createPayment(merchant.merchantId(), "gate-after-" + UUID.randomUUID(),
                paymentFor(merchant))).isInstanceOf(InvalidRequestException.class);
        assertThat(payments(merchant)).isEqualTo(1);
    }
}
