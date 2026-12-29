package com.lky.kaipay.ledger.service;

import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.common.observability.AfterCommit;
import com.lky.kaipay.ledger.domain.Account;
import com.lky.kaipay.ledger.domain.AccountType;
import com.lky.kaipay.ledger.repository.AccountRepository;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.merchant.repository.MerchantRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class AccountProvisioningService {

    public static final String SYS_CUSTOMER_RECEIVABLE_ACC = "1000-CUSTOMER-RECEIVABLE";
    public static final String SYS_PLATFORM_REVENUE_ACC = "4000-PLATFORM-FEE-REVENUE";
    public static final String SYS_PAYOUTS_IN_TRANSIT_ACC = "2100-PAYOUTS-IN-TRANSIT";

    private final AccountRepository accountRepository;
    private final MerchantRepository merchantRepository;

    @Transactional
    public Account getOrCreateSystemAccount(String accountNumber, String accountName, AccountType accountType, String currency) {
        com.lky.kaipay.common.MoneyCurrency.requireMyr(currency);
        Account account = accountRepository.findByAccountNumber(accountNumber).orElseGet(() -> {
            addIfAbsent(null, accountNumber, accountName, accountType, currency);
            return accountRepository.findByAccountNumber(accountNumber).orElseThrow(() -> unavailable(accountNumber));
        });
        validateCurrency(account, currency);
        return account;
    }

    @Transactional
    public Account getOrCreateMerchantAccount(Merchant merchant, AccountType accountType, String currency) {
        if (merchant == null) {
            throw new IllegalArgumentException("Merchant cannot be null when provisioning merchant account");
        }
        if (merchant.getId() == null) {
            throw new IllegalArgumentException("Merchant ID cannot be null when provisioning merchant account");
        }
        com.lky.kaipay.common.MoneyCurrency.requireMyr(currency);
        Account account = accountRepository.findByMerchantIdAndAccountType(merchant.getId(), accountType).orElseGet(() -> {
            Merchant attachedMerchant = merchantRepository.findById(merchant.getId()).orElse(merchant);
            String merchantName = (attachedMerchant.getName() != null) ? attachedMerchant.getName() : "Merchant";
            String accountNumber = "2000-MERCHANT-" + attachedMerchant.getId() + "-" + accountType.name();
            String rawName = merchantName + " " + accountType.name() + " Account";
            String accountName = rawName.length() > 100 ? rawName.substring(0, 100) : rawName;
            addIfAbsent(attachedMerchant.getId(), accountNumber, accountName, accountType, currency);
            // Read by owner, not by number: money must never go to an account that belongs to someone else.
            return accountRepository.findByMerchantIdAndAccountType(merchant.getId(), accountType)
                    .orElseThrow(() -> unavailable(accountNumber));
        });
        validateCurrency(account, currency);
        return account;
    }

    /**
     * Two transactions can both find an account missing. The later insert waits for the other transaction to end and
     * adds the account only if it is still missing. So it never fails on the other's account, and the caller reads the
     * one that is there.
     *
     * <p>Callers must run at READ COMMITTED, where that read sees what the other transaction committed.
     *
     * <p>A new account makes others wait until its transaction ends. Two rules rule out deadlocks. A posting locks its
     * payment, refund key or payout before it adds an account; for payments and refunds the flush before this insert
     * sees to that. And it asks for accounts in this order: customer receivable, merchant, platform revenue. Payouts in
     * transit is created in a transaction of its own.
     */
    private void addIfAbsent(UUID merchantId, String accountNumber, String accountName, AccountType accountType, String currency) {
        if (accountRepository.insertIfAbsent(merchantId, accountNumber, accountName, accountType.name(), currency) == 1) {
            AfterCommit.log(() -> log.info("Provisioned new account: merchantId={}, accountNumber={}, accountName={}, accountType={}, currency={}",
                    merchantId, accountNumber, accountName, accountType, currency));
        }
    }

    private static IllegalStateException unavailable(String accountNumber) {
        return new IllegalStateException("Account number " + accountNumber + " is taken by an account that does not match");
    }

    private void validateCurrency(Account account, String currency) {
        if (!currency.equals(account.getCurrency())) {
            throw new InvalidRequestException(ErrorCode.ACCOUNT_CURRENCY_CONFLICT,
                    "Existing account currency is incompatible with MYR activity");
        }
    }
}
