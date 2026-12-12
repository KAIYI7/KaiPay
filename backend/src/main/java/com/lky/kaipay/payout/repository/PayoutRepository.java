package com.lky.kaipay.payout.repository;

import com.lky.kaipay.payout.domain.Payout;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface PayoutRepository extends JpaRepository<Payout, UUID> {

    Optional<Payout> findByMerchantIdAndCutoff(UUID merchantId, Instant cutoff);

    List<Payout> findByCutoffOrderByIdAsc(Instant cutoff);

    /** Money already taken out of the merchant's balance whose simulated transfer is not complete. */
    @Query("SELECT COALESCE(SUM(p.amountCents), 0L) FROM Payout p WHERE p.merchantId = :merchantId AND p.status = 'PENDING'")
    Long sumPendingByMerchantId(@Param("merchantId") UUID merchantId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM Payout p WHERE p.id = :id")
    Optional<Payout> findByIdForUpdate(@Param("id") UUID id);
}
