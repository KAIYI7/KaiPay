package com.lky.kaipay.payout.repository;

import com.lky.kaipay.payout.domain.PayoutItem;
import com.lky.kaipay.payout.domain.UnpaidJournal;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
public interface PayoutItemRepository extends JpaRepository<PayoutItem, UUID> {

    /**
     * Journals with an entry on the account, posted before the cutoff, not yet paid out and not a payout's own
     * create journal. A journal whose entries on the account net to zero moves no money and is not an item.
     */
    @Query("""
            SELECT new com.lky.kaipay.payout.domain.UnpaidJournal(j.id, j.sourceType, j.postedAt,
                   SUM(CASE WHEN e.entryType = 'CREDIT' THEN e.amountCents ELSE -e.amountCents END))
            FROM LedgerEntry e JOIN e.journal j
            WHERE e.account.id = :accountId
              AND e.currency = 'MYR'
              AND j.postedAt < :cutoff
              AND NOT EXISTS (SELECT 1 FROM PayoutItem i WHERE i.journalId = j.id)
              AND NOT EXISTS (SELECT 1 FROM Payout p WHERE p.createJournalId = j.id)
            GROUP BY j.id, j.sourceType, j.postedAt
            HAVING SUM(CASE WHEN e.entryType = 'CREDIT' THEN e.amountCents ELSE -e.amountCents END) <> 0
            ORDER BY j.postedAt, j.id
            """)
    List<UnpaidJournal> findUnpaidJournals(@Param("accountId") UUID accountId, @Param("cutoff") Instant cutoff);
}
