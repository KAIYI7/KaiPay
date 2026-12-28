package com.lky.kaipay.common.exception;

import org.hibernate.exception.ConstraintViolationException;

import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Predicate;

/** Recognizes the few database refusals that a caller caused. Every other one is an internal error. */
public final class DatabaseIntegrityClassifier {

    private static final Set<String> IDEMPOTENCY_CONSTRAINTS = Set.of(
            "uk_merchant_idempotency",
            "pk_idempotency_records",
            "uk_refunds_idempotency"
    );

    /** PostgreSQL's codes for a character that it cannot store: in text, and in JSON. */
    private static final Set<String> UNSTORABLE_CHARACTER = Set.of("22021", "22P05");

    private DatabaseIntegrityClassifier() {
    }

    public static boolean isUnstorableCharacter(Throwable failure) {
        return anyCause(failure, cause -> cause instanceof SQLException refusal
                && refusal.getSQLState() != null && UNSTORABLE_CHARACTER.contains(refusal.getSQLState()));
    }

    /** Only the constraints that implement an established idempotency contract. */
    public static boolean isIdempotencyConflict(Throwable failure) {
        return anyCause(failure, cause -> cause instanceof ConstraintViolationException violation
                && "23505".equals(violation.getSQLState())
                && violation.getConstraintName() != null
                && IDEMPOTENCY_CONSTRAINTS.contains(violation.getConstraintName()));
    }

    private static boolean anyCause(Throwable failure, Predicate<Throwable> wanted) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && visited.add(cause); cause = cause.getCause()) {
            if (wanted.test(cause)) {
                return true;
            }
        }
        return false;
    }
}
