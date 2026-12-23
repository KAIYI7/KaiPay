package com.lky.kaipay.ledger.service;

import com.lky.kaipay.ledger.domain.Account;
import com.lky.kaipay.ledger.domain.AccountType;
import com.lky.kaipay.ledger.repository.AccountRepository;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.merchant.domain.MerchantStatus;
import com.lky.kaipay.merchant.repository.MerchantRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("AccountProvisioningService Unit Tests")
class AccountProvisioningServiceUnitTest {

    @Mock
    private AccountRepository accountRepository;

    @Mock
    private MerchantRepository merchantRepository;

    @InjectMocks
    private AccountProvisioningService accountProvisioningService;

    private Merchant merchant;

    @BeforeEach
    void setUp() {
        merchant = Merchant.builder()
                .id(UUID.randomUUID())
                .name("Test Merchant")
                .apiKeyHash("test-hash")
                .status(MerchantStatus.ACTIVE)
                .build();
    }

    @Test
    @DisplayName("Should return existing system account when found")
    void shouldReturnExistingSystemAccount() {
        Account existing = Account.builder()
                .id(UUID.randomUUID())
                .accountNumber(AccountProvisioningService.SYS_CUSTOMER_RECEIVABLE_ACC)
                .accountName("Customer Funds Receivable")
                .accountType(AccountType.ASSET)
                .currency("MYR")
                .build();

        when(accountRepository.findByAccountNumber(AccountProvisioningService.SYS_CUSTOMER_RECEIVABLE_ACC))
                .thenReturn(Optional.of(existing));

        Account result = accountProvisioningService.getOrCreateSystemAccount(
                AccountProvisioningService.SYS_CUSTOMER_RECEIVABLE_ACC,
                "Customer Funds Receivable",
                AccountType.ASSET,
                "MYR"
        );

        assertThat(result).isSameAs(existing);
        verify(accountRepository, never()).insertIfAbsent(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("Should add a missing system account and return the stored one, whoever added it")
    void shouldCreateNewSystemAccount() {
        Account stored = Account.builder().id(UUID.randomUUID()).currency("MYR").build();
        when(accountRepository.findByAccountNumber(AccountProvisioningService.SYS_CUSTOMER_RECEIVABLE_ACC))
                .thenReturn(Optional.empty(), Optional.of(stored));

        Account result = accountProvisioningService.getOrCreateSystemAccount(
                AccountProvisioningService.SYS_CUSTOMER_RECEIVABLE_ACC,
                "Customer Funds Receivable",
                AccountType.ASSET,
                "MYR"
        );

        assertThat(result).isSameAs(stored);
        verify(accountRepository).insertIfAbsent(null, AccountProvisioningService.SYS_CUSTOMER_RECEIVABLE_ACC,
                "Customer Funds Receivable", "ASSET", "MYR");
    }

    @Test
    @DisplayName("Should return existing merchant account when found")
    void shouldReturnExistingMerchantAccount() {
        Account existing = Account.builder()
                .id(UUID.randomUUID())
                .merchant(merchant)
                .accountNumber("2000-MERCHANT-" + merchant.getId() + "-LIABILITY")
                .accountName("Test Merchant LIABILITY Account")
                .accountType(AccountType.LIABILITY)
                .currency("MYR")
                .build();

        when(accountRepository.findByMerchantIdAndAccountType(merchant.getId(), AccountType.LIABILITY))
                .thenReturn(Optional.of(existing));

        Account result = accountProvisioningService.getOrCreateMerchantAccount(merchant, AccountType.LIABILITY, "MYR");

        assertThat(result).isSameAs(existing);
        verify(accountRepository, never()).insertIfAbsent(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("Should add a missing merchant account and return the stored one, whoever added it")
    void shouldCreateNewMerchantAccount() {
        Account stored = Account.builder().id(UUID.randomUUID()).merchant(merchant).currency("MYR").build();
        when(accountRepository.findByMerchantIdAndAccountType(merchant.getId(), AccountType.LIABILITY))
                .thenReturn(Optional.empty(), Optional.of(stored));
        when(merchantRepository.findById(merchant.getId())).thenReturn(Optional.of(merchant));

        Account result = accountProvisioningService.getOrCreateMerchantAccount(merchant, AccountType.LIABILITY, "MYR");

        assertThat(result).isSameAs(stored);
        verify(accountRepository).insertIfAbsent(merchant.getId(), "2000-MERCHANT-" + merchant.getId() + "-LIABILITY",
                "Test Merchant LIABILITY Account", "LIABILITY", "MYR");
    }

    @Test
    @DisplayName("Should refuse a merchant account number that another owner's account holds")
    void shouldRefuseMerchantAccountNumberHeldByAnotherOwner() {
        when(accountRepository.findByMerchantIdAndAccountType(merchant.getId(), AccountType.LIABILITY))
                .thenReturn(Optional.empty());
        when(merchantRepository.findById(merchant.getId())).thenReturn(Optional.of(merchant));

        assertThatThrownBy(() -> accountProvisioningService.getOrCreateMerchantAccount(merchant, AccountType.LIABILITY, "MYR"))
                .isInstanceOf(IllegalStateException.class);
        verify(accountRepository, never()).findByAccountNumber(any());
    }

    @Test
    @DisplayName("Should throw IllegalArgumentException when merchant is null")
    void shouldThrowExceptionWhenMerchantIsNull() {
        assertThatThrownBy(() -> accountProvisioningService.getOrCreateMerchantAccount(null, AccountType.LIABILITY, "MYR"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Merchant cannot be null");
    }
}
