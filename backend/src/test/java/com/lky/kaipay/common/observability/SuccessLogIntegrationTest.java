package com.lky.kaipay.common.observability;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.ledger.domain.AccountType;
import com.lky.kaipay.ledger.service.AccountProvisioningService;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.payment.service.AuthorizationDelivery;
import com.lky.kaipay.payment.service.AuthorizationRecoveryService;
import com.lky.kaipay.payment.service.acquirer.MockBankAcquirerClient;
import com.lky.kaipay.payout.AbstractPayoutIntegrationTest;
import com.lky.kaipay.payout.service.PayoutService;
import com.lky.kaipay.payout.service.PayoutService.CreateResult;
import com.lky.kaipay.payout.service.PayoutService.SettleResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The log says that something was done only if PostgreSQL has committed it. Here the commit itself is what fails. */
class SuccessLogIntegrationTest extends AbstractPayoutIntegrationTest {

    private static final List<Class<?>> SOURCES =
            List.of(PayoutService.class, AccountProvisioningService.class, AuthorizationRecoveryService.class);

    @Autowired private AccountProvisioningService accounts;
    @Autowired private AuthorizationRecoveryService recovery;
    @Autowired private MockBankAcquirerClient simulator;
    @Autowired private ObjectMapper mapper;

    private final Thread test = Thread.currentThread();
    private final ListAppender<ILoggingEvent> log = new ListAppender<>() {
        @Override
        protected void append(ILoggingEvent event) {
            if (Thread.currentThread() == test) super.append(event);
        }
    };

    @BeforeEach
    void listen() {
        log.start();
        SOURCES.forEach(source -> ((Logger) LoggerFactory.getLogger(source)).addAppender(log));
    }

    @AfterEach
    void stopListening() {
        SOURCES.forEach(source -> ((Logger) LoggerFactory.getLogger(source)).detachAppender(log));
    }

    @Override
    protected void cleanup() {
        acceptCommits();
        jdbc.update("DELETE FROM consumed_events");
        jdbc.update("DELETE FROM simulated_authorization_operations");
        super.cleanup();
    }

    @Test
    void aPayoutIsLoggedOnlyIfItWasStored() {
        Merchant merchant = merchant("Success log");
        capture(merchant, 10_000, T0.minusSeconds(60));

        refuseCommitsWith("payouts");
        assertThat(payoutService.createPayouts(T0)).singleElement()
                .satisfies(outcome -> assertThat(outcome.result()).isEqualTo(CreateResult.ERROR));
        assertThat(payoutCount()).isZero();
        assertThat(lines("Simulated payout created")).isEmpty();

        acceptCommits();
        var created = payoutService.createPayouts(T0).getFirst();
        assertThat(lines("Simulated payout created")).containsExactly("Simulated payout created: payoutId=" + created.payoutId()
                + ", merchantId=" + merchant.getId() + ", cutoff=" + T0 + ", amountCents=" + captureNet(10_000) + ", items=1");

        refuseCommitsWith("payouts");
        assertThat(payoutService.settle(T0, Set.of())).singleElement()
                .satisfies(outcome -> assertThat(outcome.result()).isEqualTo(SettleResult.ERROR));
        assertThat(payout(created.payoutId())).containsEntry("status", "PENDING");
        assertThat(lines("Simulated payout completed")).isEmpty();

        acceptCommits();
        payoutService.settle(T0, Set.of());
        assertThat(lines("Simulated payout completed")).containsExactly("Simulated payout completed: payoutId=" + created.payoutId()
                + ", merchantId=" + merchant.getId() + ", status=PAID");
    }

    @Test
    void anAccountIsLoggedOnlyIfItWasStored() {
        Merchant merchant = merchant("Success log");

        refuseCommitsWith("accounts");
        assertThatThrownBy(() -> accounts.getOrCreateMerchantAccount(merchant, AccountType.LIABILITY, "MYR"))
                .hasStackTraceContaining("refused by the test");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts", Long.class)).isZero();
        assertThat(lines("Provisioned new account")).isEmpty();

        acceptCommits();
        accounts.getOrCreateMerchantAccount(merchant, AccountType.LIABILITY, "MYR");
        assertThat(lines("Provisioned new account")).singleElement().asString()
                .startsWith("Provisioned new account: merchantId=" + merchant.getId() + ", accountNumber=2000-MERCHANT-");
    }

    @Test
    void anAuthorizationIsLoggedOnlyIfItWasStored() {
        Merchant merchant = merchant("Success log");
        UUID payment = authorized(merchant, 5000);
        jdbc.update("UPDATE payments SET status = 'CREATED', gateway_reference = NULL WHERE id = ?", payment);
        var delivery = AuthorizationDelivery.fromJson(mapper.valueToTree(Map.of("eventId", UUID.randomUUID(),
                "eventType", AuthorizationDelivery.EVENT_TYPE, "merchantId", merchant.getId(),
                "payload", Map.of("paymentId", payment, "merchantId", merchant.getId(), "amountCents", 5000, "currency", "MYR"))));
        var decided = simulator.authorize(recovery.prepareAuthorization(delivery, "success-log").orElseThrow());

        refuseCommitsWith("consumed_events");
        assertThatThrownBy(() -> recovery.completeAuthorization(delivery, "success-log", decided))
                .hasStackTraceContaining("refused by the test");
        assertThat(status(payment)).isEqualTo("PROCESSING");
        assertThat(lines("Completed authorization")).isEmpty();

        acceptCommits();
        recovery.completeAuthorization(delivery, "success-log", decided);
        assertThat(status(payment)).isEqualTo("AUTHORIZED");
        assertThat(lines("Completed authorization"))
                .containsExactly("Completed authorization with deduplication for payment " + payment);
    }

    /** Every statement works, and then the commit of a transaction that wrote this table is refused. */
    private void refuseCommitsWith(String table) {
        jdbc.execute("CREATE FUNCTION success_log_refusal() RETURNS trigger LANGUAGE plpgsql AS "
                + "$$ BEGIN RAISE EXCEPTION 'refused by the test'; END $$");
        jdbc.execute("CREATE CONSTRAINT TRIGGER success_log_refusal AFTER INSERT OR UPDATE ON " + table
                + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION success_log_refusal()");
    }

    private void acceptCommits() {
        jdbc.execute("DROP FUNCTION IF EXISTS success_log_refusal() CASCADE");
    }

    private String status(UUID payment) {
        return jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, payment);
    }

    private List<String> lines(String start) {
        return log.list.stream().map(ILoggingEvent::getFormattedMessage).filter(line -> line.startsWith(start)).toList();
    }
}
