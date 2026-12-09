package com.lky.kaipay.payout.service;

import com.lky.kaipay.common.MoneyCurrency;
import com.lky.kaipay.common.observability.FailureDiagnostics;
import com.lky.kaipay.ledger.domain.Account;
import com.lky.kaipay.ledger.domain.AccountType;
import com.lky.kaipay.ledger.domain.Journal;
import com.lky.kaipay.ledger.repository.AccountRepository;
import com.lky.kaipay.ledger.repository.LedgerEntryRepository;
import com.lky.kaipay.ledger.repository.MerchantAccountRef;
import com.lky.kaipay.ledger.service.LedgerService;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.payout.domain.Payout;
import com.lky.kaipay.payout.domain.PayoutItem;
import com.lky.kaipay.payout.domain.PayoutStatus;
import com.lky.kaipay.payout.domain.UnpaidJournal;
import com.lky.kaipay.payout.repository.PayoutItemRepository;
import com.lky.kaipay.payout.repository.PayoutRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Simulated merchant payouts (option B, itemized). No bank, file or real transfer exists.
 *
 * <p>Create: one transaction per merchant locks the merchant's liability account row, re-checks the
 * {@code (merchant, cutoff)} cycle key, holds (skips) a merchant that is not ACTIVE, selects the unpaid journals
 * posted before the cutoff, posts the create journal and writes the payout with its items. Settle: one transaction per payout locks the payout row, checks it
 * is still PENDING and posts exactly one terminal journal. A crash between the two leaves PENDING payouts, which a
 * later settle finishes.
 */
@Slf4j
@Service
public class PayoutService {

    private final AccountRepository accountRepository;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final PayoutRepository payoutRepository;
    private final PayoutItemRepository payoutItemRepository;
    private final LedgerService ledgerService;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public PayoutService(AccountRepository accountRepository,
                         LedgerEntryRepository ledgerEntryRepository,
                         PayoutRepository payoutRepository,
                         PayoutItemRepository payoutItemRepository,
                         LedgerService ledgerService,
                         PlatformTransactionManager transactionManager) {
        this.accountRepository = accountRepository;
        this.ledgerEntryRepository = ledgerEntryRepository;
        this.payoutRepository = payoutRepository;
        this.payoutItemRepository = payoutItemRepository;
        this.ledgerService = ledgerService;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = Clock.systemUTC();
    }

    /**
     * SKIPPED_NOT_ACTIVE: the merchant is SUSPENDED or INACTIVE, so its balance is held (nothing is posted) and paid
     * by the first run after it is ACTIVE again. ERROR: this merchant's transaction rolled back; other merchants are
     * unaffected and a re-run retries it.
     */
    public enum CreateResult { CREATED, EXISTING, NOTHING_DUE, CARRIED_FORWARD, SKIPPED_NOT_MYR, SKIPPED_NOT_ACTIVE, ERROR }

    /**
     * amountCents is the payout amount, or the non-positive net that carries forward; null when not applicable.
     * reason is set only for ERROR: a failure category (exception type and SQLSTATE), never a message.
     */
    public record CreateOutcome(UUID merchantId, CreateResult result, UUID payoutId, Long amountCents, int itemCount,
                                String reason) {
        CreateOutcome(UUID merchantId, CreateResult result, UUID payoutId, Long amountCents, int itemCount) {
            this(merchantId, result, payoutId, amountCents, itemCount, null);
        }
    }

    /** ERROR: this payout's transaction rolled back and it is still PENDING; a re-run retries it. */
    public enum SettleResult { PAID, FAILED, ALREADY_PAID, ALREADY_FAILED, ERROR }

    /** reason is set only for ERROR: a failure category (exception type and SQLSTATE), never a message. */
    public record SettleOutcome(UUID payoutId, UUID merchantId, SettleResult result, long amountCents, String reason) {
        SettleOutcome(UUID payoutId, UUID merchantId, SettleResult result, long amountCents) {
            this(payoutId, merchantId, result, amountCents, null);
        }
    }

    /** Creates at most one payout per merchant for the cycle ending at the cutoff (exclusive). */
    public List<CreateOutcome> createPayouts(Instant cutoff) {
        requireCutoff(cutoff);
        ensureInTransitAccount();
        List<CreateOutcome> outcomes = new ArrayList<>();
        for (MerchantAccountRef account : accountRepository.findMerchantAccountsByType(AccountType.LIABILITY)) {
            try {
                outcomes.add(transactions.execute(status -> createForAccount(account.accountId(), cutoff)));
            } catch (RuntimeException failure) {
                // One merchant's failure (a lock timeout, a broken row) must not stop the others.
                String reason = FailureDiagnostics.summary(failure);
                log.warn("Simulated payout create failed for merchant {}: {}", account.merchantId(), reason);
                outcomes.add(new CreateOutcome(account.merchantId(), CreateResult.ERROR, null, null, 0, reason));
            }
        }
        return outcomes;
    }

    /** One merchant's payout for the cycle, in its own transaction. Public for coordinated concurrency tests. */
    public CreateOutcome createForMerchant(UUID merchantId, Instant cutoff) {
        requireCutoff(cutoff);
        ensureInTransitAccount();
        return transactions.execute(status -> {
            Account account = accountRepository.findByMerchantIdAndAccountType(merchantId, AccountType.LIABILITY)
                    .orElseThrow(() -> new IllegalArgumentException("Merchant has no liability account"));
            return createForAccount(account.getId(), cutoff);
        });
    }

    private CreateOutcome createForAccount(UUID accountId, Instant cutoff) {
        // Two runs for one merchant run one after the other from here; every check below is made under the lock.
        Account account = accountRepository.findByIdForUpdate(accountId).orElseThrow();
        Merchant merchant = account.getMerchant();
        UUID merchantId = merchant.getId();
        if (!MoneyCurrency.MYR.equals(account.getCurrency())
                || ledgerEntryRepository.hasConflictingAccountCurrency(accountId)) {
            return new CreateOutcome(merchantId, CreateResult.SKIPPED_NOT_MYR, null, null, 0);
        }
        var existing = payoutRepository.findByMerchantIdAndCutoff(merchantId, cutoff);
        if (existing.isPresent()) {
            Payout payout = existing.get();
            return new CreateOutcome(merchantId, CreateResult.EXISTING, payout.getId(), payout.getAmountCents(),
                    payout.getItemCount());
        }
        if (!merchant.isActive()) {
            // Hold: like payments, logins and webhooks, nothing flows to a SUSPENDED or INACTIVE merchant. The items
            // stay unpaid, so the balance carries forward intact. PENDING payouts created earlier still settle. The
            // status is read, not locked: a suspension committed while this run is past this check lets this run's
            // payout through, and it settles normally (status changes only by operator SQL).
            return new CreateOutcome(merchantId, CreateResult.SKIPPED_NOT_ACTIVE, null, null, 0);
        }

        List<UnpaidJournal> unpaid = payoutItemRepository.findUnpaidJournals(accountId, cutoff);
        if (unpaid.isEmpty()) {
            return new CreateOutcome(merchantId, CreateResult.NOTHING_DUE, null, null, 0);
        }
        long net = 0;
        for (UnpaidJournal journal : unpaid) {
            net = Math.addExact(net, journal.amountCents());
        }
        if (net <= 0) {
            // A zero or negative net moves nothing; the items stay unpaid and the next cycle nets them.
            return new CreateOutcome(merchantId, CreateResult.CARRIED_FORWARD, null, net, unpaid.size());
        }

        UUID payoutId = UUID.randomUUID();
        Journal created = ledgerService.recordPayoutCreated(payoutId, merchant, account, net);
        payoutRepository.flush(); // The payout row references the journal by id, not by association.
        payoutRepository.saveAndFlush(
                Payout.pending(payoutId, merchantId, cutoff, net, account.getCurrency(), unpaid.size(), created.getId()));
        List<PayoutItem> items = unpaid.stream().map(j -> PayoutItem.of(payoutId, merchantId, j)).toList();
        payoutItemRepository.saveAllAndFlush(items);
        log.info("Simulated payout created: payoutId={}, merchantId={}, cutoff={}, amountCents={}, items={}",
                payoutId, merchantId, cutoff, net, items.size());
        return new CreateOutcome(merchantId, CreateResult.CREATED, payoutId, net, items.size());
    }

    /**
     * Completes every PENDING payout of the cycle: FAILED for the named payouts, PAID for the rest. Every named
     * payout must belong to the cycle; otherwise nothing changes.
     */
    public List<SettleOutcome> settle(Instant cutoff, Set<UUID> failPayoutIds) {
        requireCutoff(cutoff);
        Set<UUID> fail = Set.copyOf(Objects.requireNonNull(failPayoutIds));
        List<Payout> cycle = payoutRepository.findByCutoffOrderByIdAsc(cutoff);
        Set<UUID> inCycle = new HashSet<>();
        cycle.forEach(p -> inCycle.add(p.getId()));
        if (!inCycle.containsAll(fail)) {
            throw new IllegalArgumentException("Every payout to fail must belong to the cycle");
        }
        List<SettleOutcome> outcomes = new ArrayList<>();
        for (Payout payout : cycle) {
            if (payout.getStatus() == PayoutStatus.PENDING || fail.contains(payout.getId())) {
                PayoutStatus target = fail.contains(payout.getId()) ? PayoutStatus.FAILED : PayoutStatus.PAID;
                try {
                    outcomes.add(complete(payout.getId(), target));
                } catch (RuntimeException failure) {
                    String reason = FailureDiagnostics.summary(failure);
                    log.warn("Simulated payout settle failed for payout {}: {}", payout.getId(), reason);
                    outcomes.add(new SettleOutcome(payout.getId(), payout.getMerchantId(), SettleResult.ERROR,
                            payout.getAmountCents(), reason));
                }
            }
        }
        return outcomes;
    }

    /** Moves one PENDING payout to PAID or FAILED; a terminal payout is returned unchanged. */
    public SettleOutcome complete(UUID payoutId, PayoutStatus target) {
        if (target == null || !target.isTerminal()) {
            throw new IllegalArgumentException("Target status must be PAID or FAILED");
        }
        ensureInTransitAccount();
        return transactions.execute(status -> {
            // The check and the write happen under the same row lock: two confirmations cannot both pass.
            Payout payout = payoutRepository.findByIdForUpdate(payoutId)
                    .orElseThrow(() -> new IllegalArgumentException("Payout not found"));
            if (payout.getStatus().isTerminal()) {
                return new SettleOutcome(payout.getId(), payout.getMerchantId(),
                        payout.getStatus() == PayoutStatus.PAID ? SettleResult.ALREADY_PAID : SettleResult.ALREADY_FAILED,
                        payout.getAmountCents());
            }
            Merchant merchant = accountRepository.findByMerchantIdAndAccountType(payout.getMerchantId(), AccountType.LIABILITY)
                    .orElseThrow().getMerchant();
            Instant now = clock.instant();
            if (target == PayoutStatus.PAID) {
                Journal paid = ledgerService.recordPayoutPaid(payout.getId(), merchant, payout.getAmountCents());
                payoutRepository.flush();
                payout.markPaid(paid.getId(), now);
            } else {
                Journal failed = ledgerService.recordPayoutFailed(payout.getId(), merchant, payout.getAmountCents());
                payoutRepository.flush();
                payout.markFailed(failed.getId(), now);
            }
            payoutRepository.saveAndFlush(payout);
            log.info("Simulated payout completed: payoutId={}, merchantId={}, status={}",
                    payout.getId(), payout.getMerchantId(), payout.getStatus());
            return new SettleOutcome(payout.getId(), payout.getMerchantId(),
                    target == PayoutStatus.PAID ? SettleResult.PAID : SettleResult.FAILED, payout.getAmountCents());
        });
    }

    private void requireCutoff(Instant cutoff) {
        Objects.requireNonNull(cutoff, "cutoff");
        if (cutoff.getNano() != 0) {
            throw new IllegalArgumentException("Cutoff must be a whole second");
        }
        if (cutoff.isAfter(clock.instant())) {
            throw new IllegalArgumentException("Cutoff must not be in the future");
        }
    }

    /** Provision the system account once, outside the per-merchant transactions, tolerating a concurrent creator. */
    private void ensureInTransitAccount() {
        try {
            transactions.executeWithoutResult(status -> ledgerService.payoutsInTransit());
        } catch (DataIntegrityViolationException concurrentCreate) {
            transactions.executeWithoutResult(status -> ledgerService.payoutsInTransit());
        }
    }
}
