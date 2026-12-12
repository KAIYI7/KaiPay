package com.lky.kaipay.payout;

import com.lky.kaipay.ledger.service.MerchantBalanceService;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.payout.repository.PayoutRepository;
import com.lky.kaipay.payout.service.PayoutService.CreateResult;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockingDetails;

/** The balance and the in-transit amount must come from one snapshot, or a payout could be counted twice. */
class MerchantBalanceSnapshotIntegrationTest extends AbstractPayoutIntegrationTest {

    @Autowired MerchantBalanceService balances;
    @MockitoSpyBean PayoutRepository payoutRepository;

    @Test
    void aPayoutCommittedBetweenTheTwoReadsIsNotCountedTwice() {
        Merchant merchant = merchant("Payout snapshot");
        capture(merchant, 10_000, T0.plusSeconds(10));
        long net = captureNet(10_000);
        // The balance is already read here. The payout runs in its own transaction and commits before the second read.
        Answer<?> realRead = mockingDetails(payoutRepository).getMockCreationSettings().getDefaultAnswer();
        AtomicBoolean created = new AtomicBoolean();
        doAnswer(read -> {
            if (created.compareAndSet(false, true)) {
                assertThat(payoutService.createForMerchant(merchant.getId(), T0.plusSeconds(60)).result()).isEqualTo(CreateResult.CREATED);
            }
            return realRead.answer(read);
        }).when(payoutRepository).sumPendingByMerchantId(merchant.getId());

        var during = balances.getMerchantBalance(merchant.getId());
        assertThat(during.getAvailableBalanceCents()).isEqualTo(net);
        assertThat(during.getInTransitCents()).isZero();

        var after = balances.getMerchantBalance(merchant.getId());
        assertThat(after.getAvailableBalanceCents()).isZero();
        assertThat(after.getInTransitCents()).isEqualTo(net);
    }
}
