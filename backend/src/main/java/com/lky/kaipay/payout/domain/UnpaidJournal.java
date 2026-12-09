package com.lky.kaipay.payout.domain;

import com.lky.kaipay.ledger.domain.JournalSourceType;

import java.time.Instant;
import java.util.UUID;

/** A journal not yet paid out, with its signed effect (credits minus debits) on the merchant liability account. */
public record UnpaidJournal(UUID journalId, JournalSourceType sourceType, Instant postedAt, Long amountCents) {
}
