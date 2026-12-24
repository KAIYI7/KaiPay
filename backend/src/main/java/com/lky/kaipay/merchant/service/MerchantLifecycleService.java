package com.lky.kaipay.merchant.service;

import com.lky.kaipay.merchant.domain.MerchantStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Creates merchants and changes their status; each writes one merchant_status_events row in the same transaction.
 * Over HTTP, only approving a merchant application writes through it, to create one. No money moves: ledger accounts are
 * still created at a merchant's first posting.
 *
 * <p>It joins the caller's transaction when there is one, so a larger step can include a creation atomically. It uses
 * JDBC only: the operator command builds it without a Spring context, and a Merchant entity already loaded in the
 * caller's persistence context does not see a change made here.
 */
@Service
public class MerchantLifecycleService {

    /** A merchant needs a customer before it can take a payment. Unique per merchant, so one address serves all. */
    public static final String DEFAULT_CUSTOMER_EMAIL = "demo-customer@example.invalid";
    private static final String DEFAULT_CUSTOMER_NAME = "Demo Customer";
    private static final int MAX_NAME_LENGTH = 100;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public MerchantLifecycleService(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /** Who made a change and why. The actor is whatever the caller established; a command line only declares it. */
    public record Attribution(String actor, String reasonCode) {
        private static final Pattern ACTOR = Pattern.compile("[A-Za-z0-9_-]{1,100}");
        private static final Pattern REASON_CODE = Pattern.compile("[A-Z_]{1,40}");

        public Attribution {
            if (actor == null || !ACTOR.matcher(actor).matches()) {
                throw new IllegalArgumentException("Actor must be 1 to 100 letters, digits, '_' or '-'");
            }
            if (reasonCode == null || !REASON_CODE.matcher(reasonCode).matches()) {
                throw new IllegalArgumentException("Reason code must be 1 to 40 of A-Z and '_'");
            }
        }
    }

    /** customerId is the merchant's default customer, or null if it has none. */
    public record MerchantRef(UUID merchantId, UUID customerId, MerchantStatus status) {
    }

    public enum ChangeResult { CHANGED, NOT_FOUND, STATUS_MISMATCH }

    /** status is the merchant's status now, or null when it was not found. */
    public record StatusChange(ChangeResult result, MerchantStatus status) {
    }

    /** Trims the name; rejects a blank or over-long one and control characters. */
    public static String normalizeName(String name) {
        String normalized = name == null ? "" : name.strip();
        if (normalized.isEmpty() || normalized.length() > MAX_NAME_LENGTH
                || normalized.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Merchant name must be 1 to 100 characters without control characters");
        }
        return normalized;
    }

    /** Creates an ACTIVE merchant, its default synthetic customer and its first event. Names need not be unique. */
    public MerchantRef create(String name, Attribution by) {
        String normalized = normalizeName(name);
        Objects.requireNonNull(by);
        return transactions.execute(status -> {
            UUID merchantId = UUID.randomUUID();
            UUID customerId = UUID.randomUUID();
            jdbc.update("INSERT INTO merchants (id, name, status) VALUES (?, ?, ?)",
                    merchantId, normalized, MerchantStatus.ACTIVE.name());
            jdbc.update("INSERT INTO customers (id, merchant_id, email, full_name) VALUES (?, ?, ?, ?)",
                    customerId, merchantId, DEFAULT_CUSTOMER_EMAIL, DEFAULT_CUSTOMER_NAME);
            recordEvent(merchantId, null, MerchantStatus.ACTIVE, by);
            return new MerchantRef(merchantId, customerId, MerchantStatus.ACTIVE);
        });
    }

    /**
     * Moves a merchant from the expected status to another. The caller states what it believes the status is: if
     * someone else changed it first, nothing happens and the current status is returned.
     */
    public StatusChange changeStatus(UUID merchantId, MerchantStatus expected, MerchantStatus next, Attribution by) {
        Objects.requireNonNull(merchantId);
        Objects.requireNonNull(by);
        if (expected == null || !expected.canTransitionTo(next)) {
            throw new IllegalArgumentException("Merchant cannot move from " + expected + " to " + next);
        }
        return transactions.execute(status -> {
            // NO KEY UPDATE serializes status changes and webhook enrollment for this merchant, but not the key-share
            // locks that payment, customer and journal inserts take on it.
            List<MerchantStatus> locked = jdbc.query("SELECT status FROM merchants WHERE id = ? FOR NO KEY UPDATE",
                    (row, index) -> MerchantStatus.valueOf(row.getString("status")), merchantId);
            if (locked.isEmpty()) {
                return new StatusChange(ChangeResult.NOT_FOUND, null);
            }
            MerchantStatus current = locked.getFirst();
            if (current != expected) {
                return new StatusChange(ChangeResult.STATUS_MISMATCH, current);
            }
            jdbc.update("UPDATE merchants SET status = ?, updated_at = clock_timestamp() WHERE id = ?",
                    next.name(), merchantId);
            recordEvent(merchantId, current, next, by);
            return new StatusChange(ChangeResult.CHANGED, next);
        });
    }

    /** Merchants with this name, ignoring case, oldest first; at most 20. */
    public List<MerchantRef> findByName(String name) {
        return find("lower(m.name) = lower(?) ORDER BY m.created_at, m.id LIMIT 20", normalizeName(name));
    }

    public Optional<MerchantRef> find(UUID merchantId) {
        return find("m.id = ?", merchantId).stream().findFirst();
    }

    private List<MerchantRef> find(String condition, Object value) {
        return jdbc.query("""
                SELECT m.id, c.id AS customer_id, m.status
                  FROM merchants m LEFT JOIN customers c ON c.merchant_id = m.id AND c.email = ?
                 WHERE\s""" + condition, (row, index) -> new MerchantRef(row.getObject("id", UUID.class),
                row.getObject("customer_id", UUID.class), MerchantStatus.valueOf(row.getString("status"))),
                DEFAULT_CUSTOMER_EMAIL, value);
    }

    private void recordEvent(UUID merchantId, MerchantStatus from, MerchantStatus to, Attribution by) {
        jdbc.update("INSERT INTO merchant_status_events (merchant_id, from_status, to_status, actor, reason_code) "
                + "VALUES (?, ?, ?, ?, ?)", merchantId, from == null ? null : from.name(), to.name(), by.actor(), by.reasonCode());
    }
}
