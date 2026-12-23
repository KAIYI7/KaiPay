package com.lky.kaipay.ledger.repository;

import com.lky.kaipay.ledger.domain.Account;
import com.lky.kaipay.ledger.domain.AccountType;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface AccountRepository extends JpaRepository<Account, UUID> {

    Optional<Account> findByAccountNumber(String accountNumber);

    Optional<Account> findByMerchantIdAndAccountType(UUID merchantId, AccountType accountType);

    List<Account> findByMerchantId(UUID merchantId);

    /**
     * Adds the account unless its number is taken; returns the number of rows added. While another transaction is
     * adding the same number, this waits for it to end instead of failing.
     */
    @Modifying
    @Query(value = "INSERT INTO accounts (merchant_id, account_number, account_name, account_type, currency) "
            + "VALUES (:merchantId, :accountNumber, :accountName, :accountType, :currency) "
            + "ON CONFLICT (account_number) DO NOTHING", nativeQuery = true)
    int insertIfAbsent(@Param("merchantId") UUID merchantId, @Param("accountNumber") String accountNumber,
                       @Param("accountName") String accountName, @Param("accountType") String accountType,
                       @Param("currency") String currency);

    /**
     * Serializes payout runs for one merchant. On PostgreSQL this is FOR NO KEY UPDATE, which does not conflict with
     * the key-share lock a ledger insert takes, so captures and refunds never wait for a payout run.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM Account a WHERE a.id = :id")
    Optional<Account> findByIdForUpdate(@Param("id") UUID id);

    @Query("SELECT new com.lky.kaipay.ledger.repository.MerchantAccountRef(a.id, a.merchant.id) FROM Account a "
            + "WHERE a.merchant IS NOT NULL AND a.accountType = :accountType ORDER BY a.accountNumber")
    List<MerchantAccountRef> findMerchantAccountsByType(@Param("accountType") AccountType accountType);
}
