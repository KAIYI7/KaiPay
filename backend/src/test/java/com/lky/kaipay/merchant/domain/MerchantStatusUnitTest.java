package com.lky.kaipay.merchant.domain;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static com.lky.kaipay.merchant.domain.MerchantStatus.ACTIVE;
import static com.lky.kaipay.merchant.domain.MerchantStatus.INACTIVE;
import static com.lky.kaipay.merchant.domain.MerchantStatus.SUSPENDED;
import static org.assertj.core.api.Assertions.assertThat;

class MerchantStatusUnitTest {

    @Test
    void onlyTheListedTransitionsAreAllowed() {
        Set<String> allowed = Set.of("ACTIVE>SUSPENDED", "ACTIVE>INACTIVE", "SUSPENDED>ACTIVE", "SUSPENDED>INACTIVE",
                "INACTIVE>ACTIVE");
        for (MerchantStatus from : MerchantStatus.values()) {
            for (MerchantStatus to : MerchantStatus.values()) {
                assertThat(from.canTransitionTo(to)).as("%s -> %s", from, to).isEqualTo(allowed.contains(from + ">" + to));
            }
            assertThat(from.canTransitionTo(null)).isFalse();
        }
    }

    @Test
    void onlyAnActiveMerchantIsActive() {
        assertThat(Merchant.builder().name("Unit").status(ACTIVE).build().isActive()).isTrue();
        assertThat(Merchant.builder().name("Unit").status(SUSPENDED).build().isActive()).isFalse();
        assertThat(Merchant.builder().name("Unit").status(INACTIVE).build().isActive()).isFalse();
    }
}
