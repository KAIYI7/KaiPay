package com.lky.kaipay.ledger.service;

import com.lky.kaipay.common.exception.InvalidJournalException;
import com.lky.kaipay.common.exception.UnbalancedJournalException;
import com.lky.kaipay.common.observability.AfterCommit;
import com.lky.kaipay.ledger.domain.Account;
import com.lky.kaipay.ledger.domain.AccountType;
import com.lky.kaipay.ledger.domain.EntryType;
import com.lky.kaipay.ledger.domain.Journal;
import com.lky.kaipay.ledger.domain.JournalSourceType;
import com.lky.kaipay.ledger.domain.LedgerEntry;
import com.lky.kaipay.ledger.repository.JournalRepository;
import com.lky.kaipay.ledger.repository.LedgerEntryRepository;
import com.lky.kaipay.ledger.service.dto.LedgerEntryRequest;
import com.lky.kaipay.merchant.domain.Merchant;
import com.lky.kaipay.payment.domain.Payment;
import com.lky.kaipay.refund.domain.Refund;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class LedgerService {

    private final JournalRepository journalRepository;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final AccountProvisioningService accountProvisioningService;

    @Transactional
    public Journal postJournal(
            JournalSourceType sourceType,
            String sourceId,
            UUID eventId,
            Merchant merchant,
            String description,
            List<LedgerEntryRequest> entries
    ) {
        if (eventId != null) {
            Optional<Journal> existing = journalRepository.findBySourceTypeAndSourceIdAndEventId(sourceType, sourceId, eventId);
            if (existing.isPresent()) {
                log.info("Idempotent journal request detected for sourceType={}, sourceId={}, eventId={}. Returning existing journal {}",
                        sourceType, sourceId, eventId, existing.get().getJournalNumber());
                return existing.get();
            }
        }

        if (entries == null || entries.isEmpty()) {
            throw new InvalidJournalException("Journal entries list cannot be null or empty");
        }

        for (LedgerEntryRequest entry : entries) {
            if (entry.account() == null) {
                throw new InvalidJournalException("Ledger entry must have an associated account");
            }
            if (entry.entryType() == null) {
                throw new InvalidJournalException("Ledger entry must have an entry type (DEBIT or CREDIT)");
            }
            if (entry.amountCents() <= 0) {
                throw new InvalidJournalException("Ledger entry amount must be strictly greater than zero sen");
            }
            if (!com.lky.kaipay.common.MoneyCurrency.MYR.equals(entry.currency())
                    || !entry.currency().equals(entry.account().getCurrency())) {
                throw new InvalidJournalException("New journal entries and accounts must use MYR");
            }
        }

        long totalDebit = entries.stream()
                .filter(e -> e.entryType() == EntryType.DEBIT)
                .mapToLong(LedgerEntryRequest::amountCents)
                .sum();

        long totalCredit = entries.stream()
                .filter(e -> e.entryType() == EntryType.CREDIT)
                .mapToLong(LedgerEntryRequest::amountCents)
                .sum();

        if (totalDebit != totalCredit) {
            throw new UnbalancedJournalException(
                    String.format("Unbalanced journal: total debit (%d sen) does not match total credit (%d sen)",
                            totalDebit, totalCredit)
            );
        }

        if (totalDebit <= 0) {
            throw new InvalidJournalException("Journal total debit and credit amounts must be strictly positive");
        }

        // The whole UUID: the column is unique, and 8 hex digits would repeat within tens of thousands of journals.
        String journalNumber = "JNL-" + UUID.randomUUID().toString().toUpperCase();

        Journal journal = Journal.builder()
                .journalNumber(journalNumber)
                .sourceType(sourceType)
                .sourceId(sourceId)
                .eventId(eventId)
                .merchant(merchant)
                .description(description)
                .build();

        for (LedgerEntryRequest req : entries) {
            LedgerEntry entry = LedgerEntry.builder()
                    .account(req.account())
                    .entryType(req.entryType())
                    .amountCents(req.amountCents())
                    .currency(req.currency())
                    .build();
            journal.addEntry(entry);
        }

        Journal savedJournal = journalRepository.save(journal);
        AfterCommit.log(() -> log.info("Posted journal {} for sourceType={}, sourceId={}, eventId={}, totalAmountCents={}",
                savedJournal.getJournalNumber(), sourceType, sourceId, eventId, totalDebit));

        return savedJournal;
    }

    /** 2.9% in whole sen, half a sen rounded up. In integers, because a double cannot hold 0.029 exactly. */
    static long percentageFee(long amountCents) {
        return (Math.multiplyExact(amountCents, 29) + 500) / 1000;
    }

    @Transactional
    public Journal recordPaymentCapture(Payment payment, UUID eventId) {
        com.lky.kaipay.common.MoneyCurrency.requireMyr(payment.getCurrency());
        long feeCents = percentageFee(payment.getAmountCents()) + 30;
        feeCents = Math.min(feeCents, payment.getAmountCents());
        long netMerchantCents = payment.getAmountCents() - feeCents;

        Account receivable = accountProvisioningService.getOrCreateSystemAccount(
                AccountProvisioningService.SYS_CUSTOMER_RECEIVABLE_ACC,
                "Customer Funds Receivable",
                AccountType.ASSET,
                payment.getCurrency()
        );

        Account payable = accountProvisioningService.getOrCreateMerchantAccount(
                payment.getMerchant(),
                AccountType.LIABILITY,
                payment.getCurrency()
        );

        Account revenue = accountProvisioningService.getOrCreateSystemAccount(
                AccountProvisioningService.SYS_PLATFORM_REVENUE_ACC,
                "Platform Fee Revenue",
                AccountType.REVENUE,
                payment.getCurrency()
        );

        List<LedgerEntryRequest> entries = new ArrayList<>();
        entries.add(new LedgerEntryRequest(receivable, EntryType.DEBIT, payment.getAmountCents(), payment.getCurrency()));
        if (netMerchantCents > 0) {
            entries.add(new LedgerEntryRequest(payable, EntryType.CREDIT, netMerchantCents, payment.getCurrency()));
        }
        if (feeCents > 0) {
            entries.add(new LedgerEntryRequest(revenue, EntryType.CREDIT, feeCents, payment.getCurrency()));
        }

        return postJournal(
                JournalSourceType.PAYMENT_CAPTURE,
                payment.getId().toString(),
                eventId,
                payment.getMerchant(),
                "Payment capture for " + payment.getId(),
                entries
        );
    }

    /**
     * The fee that a refund gives back: 2.9% of everything refunded so far, this refund included, less what earlier
     * refunds of the payment gave back. So the total is the same however a refund is split. The limits are for earlier
     * refunds that were rounded one by one.
     *
     * <p>Call it under the payment's lock, so that no other refund of it is missed, and before the refund is saved:
     * the query reads refunds, so Hibernate would write the new one first, earlier than its other rows and locks.
     */
    public long feeToReturn(UUID paymentId, long refundedBefore, long amountCents) {
        long due = percentageFee(refundedBefore + amountCents) - ledgerEntryRepository.sumFeeReturned(paymentId);
        return Math.clamp(due, 0L, amountCents);
    }

    @Transactional
    public Journal recordPaymentRefund(Payment payment, Refund refund, long feeRefundCents, UUID eventId) {
        com.lky.kaipay.common.MoneyCurrency.requireMyr(payment.getCurrency());
        if (!payment.getCurrency().equals(refund.getCurrency())) {
            throw new InvalidJournalException("Refund currency must match payment currency");
        }
        long netMerchantRefundCents = refund.getAmountCents() - feeRefundCents;

        Account receivable = accountProvisioningService.getOrCreateSystemAccount(
                AccountProvisioningService.SYS_CUSTOMER_RECEIVABLE_ACC,
                "Customer Funds Receivable",
                AccountType.ASSET,
                refund.getCurrency()
        );

        Account payable = accountProvisioningService.getOrCreateMerchantAccount(
                payment.getMerchant(),
                AccountType.LIABILITY,
                refund.getCurrency()
        );

        Account revenue = accountProvisioningService.getOrCreateSystemAccount(
                AccountProvisioningService.SYS_PLATFORM_REVENUE_ACC,
                "Platform Fee Revenue",
                AccountType.REVENUE,
                refund.getCurrency()
        );

        List<LedgerEntryRequest> entries = new ArrayList<>();
        if (netMerchantRefundCents > 0) {
            entries.add(new LedgerEntryRequest(payable, EntryType.DEBIT, netMerchantRefundCents, refund.getCurrency()));
        }
        if (feeRefundCents > 0) {
            entries.add(new LedgerEntryRequest(revenue, EntryType.DEBIT, feeRefundCents, refund.getCurrency()));
        }
        entries.add(new LedgerEntryRequest(receivable, EntryType.CREDIT, refund.getAmountCents(), refund.getCurrency()));

        return postJournal(
                JournalSourceType.PAYMENT_REFUND,
                refund.getId().toString(),
                eventId,
                payment.getMerchant(),
                "Payment refund for " + payment.getId() + ", refund " + refund.getId(),
                entries
        );
    }

    /** Simulated payout created: the merchant's balance drops at once, so the same money cannot be paid twice. */
    @Transactional
    public Journal recordPayoutCreated(UUID payoutId, Merchant merchant, Account merchantLiability, long amountCents) {
        if (merchantLiability.getMerchant() == null
                || !merchantLiability.getMerchant().getId().equals(merchant.getId())
                || merchantLiability.getAccountType() != AccountType.LIABILITY) {
            throw new InvalidJournalException("Payout must debit the merchant's own liability account");
        }
        return postJournal(
                JournalSourceType.SETTLEMENT,
                payoutId.toString(),
                payoutEventId(payoutId, PayoutStep.CREATED),
                merchant,
                "Simulated payout " + payoutId + " created",
                List.of(
                        new LedgerEntryRequest(merchantLiability, EntryType.DEBIT, amountCents, merchantLiability.getCurrency()),
                        new LedgerEntryRequest(payoutsInTransit(), EntryType.CREDIT, amountCents, merchantLiability.getCurrency())
                )
        );
    }

    /** Simulated transfer done: the acquirer receivable pays the merchant's share directly. */
    @Transactional
    public Journal recordPayoutPaid(UUID payoutId, Merchant merchant, long amountCents) {
        Account inTransit = payoutsInTransit();
        Account receivable = accountProvisioningService.getOrCreateSystemAccount(
                AccountProvisioningService.SYS_CUSTOMER_RECEIVABLE_ACC,
                "Customer Funds Receivable",
                AccountType.ASSET,
                inTransit.getCurrency()
        );
        return postJournal(
                JournalSourceType.SETTLEMENT,
                payoutId.toString(),
                payoutEventId(payoutId, PayoutStep.PAID),
                merchant,
                "Simulated payout " + payoutId + " paid",
                List.of(
                        new LedgerEntryRequest(inTransit, EntryType.DEBIT, amountCents, inTransit.getCurrency()),
                        new LedgerEntryRequest(receivable, EntryType.CREDIT, amountCents, inTransit.getCurrency())
                )
        );
    }

    /** Simulated transfer failed: the money returns to the merchant's balance as a new row, never an edit. */
    @Transactional
    public Journal recordPayoutFailed(UUID payoutId, Merchant merchant, long amountCents) {
        Account inTransit = payoutsInTransit();
        Account payable = accountProvisioningService.getOrCreateMerchantAccount(
                merchant, AccountType.LIABILITY, inTransit.getCurrency());
        return postJournal(
                JournalSourceType.SETTLEMENT,
                payoutId.toString(),
                payoutEventId(payoutId, PayoutStep.FAILED),
                merchant,
                "Simulated payout " + payoutId + " failed and returned",
                List.of(
                        new LedgerEntryRequest(inTransit, EntryType.DEBIT, amountCents, inTransit.getCurrency()),
                        new LedgerEntryRequest(payable, EntryType.CREDIT, amountCents, inTransit.getCurrency())
                )
        );
    }

    public Account payoutsInTransit() {
        return accountProvisioningService.getOrCreateSystemAccount(
                AccountProvisioningService.SYS_PAYOUTS_IN_TRANSIT_ACC,
                "Payouts In Transit",
                AccountType.LIABILITY,
                com.lky.kaipay.common.MoneyCurrency.MYR
        );
    }

    public enum PayoutStep { CREATED, PAID, FAILED }

    /** Deterministic, never NULL: the journal unique key rejects a second journal for the same payout step. */
    public static UUID payoutEventId(UUID payoutId, PayoutStep step) {
        return UUID.nameUUIDFromBytes(("kaipay-payout:" + payoutId + ":" + step.name())
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Transactional(readOnly = true)
    public Optional<Journal> getJournal(UUID id) {
        return journalRepository.findById(id);
    }

    @Transactional(readOnly = true)
    public Page<Journal> getMerchantJournals(UUID merchantId, Pageable pageable) {
        return journalRepository.findByMerchantId(merchantId, pageable);
    }

    @Transactional(readOnly = true)
    public Page<Journal> getAllJournals(Pageable pageable) {
        return journalRepository.findAll(pageable);
    }

    @Transactional(readOnly = true)
    public long getAccountBalance(UUID accountId) {
        if (ledgerEntryRepository.hasConflictingAccountCurrency(accountId)) {
            throw new InvalidJournalException("Stored entry currency conflicts with account currency");
        }
        Long balance = ledgerEntryRepository.calculateAccountBalance(accountId);
        return balance != null ? balance : 0L;
    }
}
