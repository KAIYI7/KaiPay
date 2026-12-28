package com.lky.kaipay.ledger.repository;

import com.lky.kaipay.ledger.domain.LedgerEntry;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, UUID> {

    List<LedgerEntry> findByJournalId(UUID journalId);

    @Query("SELECT COALESCE(SUM(CASE WHEN e.entryType = 'CREDIT' THEN e.amountCents ELSE -e.amountCents END), 0L) FROM LedgerEntry e WHERE e.account.id = :accountId AND e.currency = e.account.currency")
    Long calculateAccountBalance(@Param("accountId") UUID accountId);

    @Query("SELECT COUNT(e) > 0 FROM LedgerEntry e WHERE e.account.id = :accountId AND e.currency <> e.account.currency")
    boolean hasConflictingAccountCurrency(@Param("accountId") UUID accountId);

    @Query("SELECT COALESCE(SUM(CASE WHEN e.entryType = 'CREDIT' THEN e.amountCents ELSE -e.amountCents END), 0L) FROM LedgerEntry e WHERE e.journal.merchant.id = :merchantId AND e.currency = 'MYR' AND e.account.currency = 'MYR' AND e.account.accountType = com.lky.kaipay.ledger.domain.AccountType.REVENUE")
    Long calculateMerchantFees(@Param("merchantId") UUID merchantId);

    /** The fee that the refunds of a payment gave back, as their journals say. */
    @Query("""
            SELECT COALESCE(SUM(CASE WHEN e.entryType = 'DEBIT' THEN e.amountCents ELSE -e.amountCents END), 0L)
            FROM LedgerEntry e JOIN e.journal j JOIN Refund r ON j.sourceId = CAST(r.id AS string)
            WHERE r.payment.id = :paymentId
              AND j.sourceType = com.lky.kaipay.ledger.domain.JournalSourceType.PAYMENT_REFUND
              AND e.account.accountType = com.lky.kaipay.ledger.domain.AccountType.REVENUE
            """)
    long sumFeeReturned(@Param("paymentId") UUID paymentId);
}
