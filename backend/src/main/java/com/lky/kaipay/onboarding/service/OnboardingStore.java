package com.lky.kaipay.onboarding.service;

import com.lky.kaipay.common.api.BoundedPageRequest;
import com.lky.kaipay.common.exception.ConflictException;
import com.lky.kaipay.common.exception.EntityNotFoundException;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.common.exception.InvalidStateTransitionException;
import com.lky.kaipay.onboarding.api.OnboardingViews.Account;
import com.lky.kaipay.onboarding.domain.ApplicationDetails;
import com.lky.kaipay.onboarding.domain.ApplicationStatus;
import com.lky.kaipay.onboarding.domain.BusinessType;
import com.lky.kaipay.onboarding.domain.RegistryCheck;
import com.lky.kaipay.onboarding.domain.ReviewReason;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * SQL for merchant applications and their history. The calling service checks who is asking and owns the transaction.
 * An applicant is passed wherever only that user's applications may be seen; null means any applicant.
 */
@Repository
class OnboardingStore {

    private static final String SELECT = """
            SELECT a.*, applicant.username AS applicant_username, recommender.username AS recommender_username,
                   invitation.invited_by, inviter.username AS inviter_username
              FROM merchant_applications a
              JOIN demo_users applicant ON applicant.id = a.applicant_user_id
              LEFT JOIN demo_users recommender ON recommender.id = a.recommended_by
              -- At most one row: an account comes from at most one invitation.
              LEFT JOIN merchant_user_invitations invitation ON invitation.user_id = a.applicant_user_id
              LEFT JOIN demo_users inviter ON inviter.id = invitation.invited_by
            """;

    private final JdbcTemplate jdbc;

    OnboardingStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** recommendedBy and merchantId follow the status; see V14. invitedBy is null for an account made by the operator. */
    record Application(UUID id, Account applicant, Account invitedBy, ApplicationStatus status, int version, ApplicationDetails details,
                       RegistryCheck registryCheck, ReviewReason reasonCode, Account recommendedBy, UUID merchantId,
                       Instant createdAt, Instant updatedAt) {
    }

    /** registryCheck is the result for the details sent with a submission, and null for any other change. */
    record Event(ApplicationStatus status, ReviewReason reasonCode, RegistryCheck registryCheck, Account actor, Instant createdAt) {
    }

    /**
     * Adds a submitted application and its first event. Empty when the user already has an open one: the unique index
     * decides, and a concurrent submission by the same user is waited for.
     */
    Optional<UUID> insert(UUID applicant, ApplicationDetails details) {
        UUID id = UUID.randomUUID();
        int inserted = jdbc.update("""
                INSERT INTO merchant_applications (id, applicant_user_id, status, version, legal_name, business_type,
                    registration_number, contact_email, website, description, registry_check)
                VALUES (?, ?, 'SUBMITTED', 1, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (applicant_user_id)
                    WHERE status IN ('SUBMITTED', 'IN_REVIEW', 'PENDING_APPROVAL', 'CHANGES_REQUESTED') DO NOTHING
                """, id, applicant, details.legalName(), details.businessType().name(), details.registrationNumber(),
                details.contactEmail(), details.website(), details.description(),
                RegistryCheck.of(details.registrationNumber()).name());
        if (inserted == 0) {
            return Optional.empty();
        }
        recordEvent(id, null, applicant);
        return Optional.of(id);
    }

    Optional<UUID> findOpen(UUID applicant) {
        return jdbc.queryForList("SELECT id FROM merchant_applications WHERE applicant_user_id = ? "
                + "AND status IN ('SUBMITTED', 'IN_REVIEW', 'PENDING_APPROVAL', 'CHANGES_REQUESTED')", UUID.class, applicant)
                .stream().findFirst();
    }

    /** Another user's application and a missing one give the same answer. */
    Application get(UUID id, UUID applicant) {
        return jdbc.query(SELECT + " WHERE a.id = ? AND (?::uuid IS NULL OR a.applicant_user_id = ?)",
                        OnboardingStore::application, id, applicant, applicant).stream().findFirst()
                .orElseThrow(() -> new EntityNotFoundException(ErrorCode.APPLICATION_NOT_FOUND, "Application not found"));
    }

    /**
     * Locks the application and checks that the move is still possible. The caller names the version it saw: if anyone
     * changed the application since, nothing happens. The lock is held until the caller's transaction ends.
     */
    Application lock(UUID id, UUID applicant, int version, ApplicationStatus next) {
        jdbc.queryForList("SELECT id FROM merchant_applications WHERE id = ? AND (?::uuid IS NULL OR applicant_user_id = ?) "
                + "FOR NO KEY UPDATE", UUID.class, id, applicant, applicant);
        // Read after the lock is granted, so this sees what a competitor committed while we waited.
        Application current = get(id, applicant);
        if (current.version() != version) {
            throw new ConflictException(ErrorCode.APPLICATION_CHANGED, "The application has changed since version " + version + ". It is now "
                    + current.status() + ", version " + current.version() + ". Reload it and try again");
        }
        if (!current.status().canTransitionTo(next)) {
            throw new InvalidStateTransitionException(ErrorCode.INVALID_APPLICATION_TRANSITION, "The application cannot move from " + current.status() + " to " + next);
        }
        return current;
    }

    void replaceDetails(UUID id, ApplicationDetails details) {
        jdbc.update("""
                UPDATE merchant_applications SET legal_name = ?, business_type = ?, registration_number = ?,
                    contact_email = ?, website = ?, description = ?, registry_check = ? WHERE id = ?
                """, details.legalName(), details.businessType().name(), details.registrationNumber(),
                details.contactEmail(), details.website(), details.description(),
                RegistryCheck.of(details.registrationNumber()).name(), id);
    }

    /**
     * Writes one change and its event. The caller got {@code current} from {@link #lock} in this transaction.
     * merchantId is the created merchant for an approval and null otherwise.
     */
    void move(Application current, ApplicationStatus next, UUID actor, ReviewReason reasonCode, UUID merchantId) {
        UUID recommendedBy = switch (next) {
            case PENDING_APPROVAL -> actor;
            case APPROVED -> current.recommendedBy().userId();
            default -> null;
        };
        jdbc.update("""
                UPDATE merchant_applications SET status = ?, version = version + 1, reason_code = ?, recommended_by = ?,
                    approved_by = ?, merchant_id = ?, updated_at = clock_timestamp() WHERE id = ?
                """, next.name(), name(reasonCode), recommendedBy, next == ApplicationStatus.APPROVED ? actor : null,
                merchantId, current.id());
        recordEvent(current.id(), current.status(), actor);
    }

    /** Oldest first, up to the version the application was read at. */
    List<Event> history(Application application) {
        return jdbc.query("""
                SELECT e.to_status, e.reason_code, e.registry_check, e.actor_user_id, u.username, e.created_at
                  FROM merchant_application_events e JOIN demo_users u ON u.id = e.actor_user_id
                 WHERE e.application_id = ? AND e.version <= ? ORDER BY e.version
                """, (rs, row) -> new Event(ApplicationStatus.valueOf(rs.getString("to_status")), reason(rs), registryCheck(rs),
                new Account(rs.getObject("actor_user_id", UUID.class), rs.getString("username")),
                rs.getTimestamp("created_at").toInstant()), application.id(), application.version());
    }

    /** Newest first. */
    Page<Application> page(UUID applicant, ApplicationStatus status, int page, int size) {
        if (page > 100) {
            throw new InvalidRequestException(ErrorCode.PAGE_OUT_OF_RANGE, "Page must not exceed 100");
        }
        Pageable pageable = BoundedPageRequest.of(page, size);
        String where = " WHERE (?::uuid IS NULL OR a.applicant_user_id = ?) AND (?::text IS NULL OR a.status = ?)";
        String statusName = status == null ? null : status.name();
        Long total = jdbc.queryForObject("SELECT count(*) FROM merchant_applications a" + where, Long.class,
                applicant, applicant, statusName, statusName);
        var rows = jdbc.query(SELECT + where + " ORDER BY a.created_at DESC, a.id LIMIT ? OFFSET ?",
                OnboardingStore::application, applicant, applicant, statusName, statusName, size, pageable.getOffset());
        return new PageImpl<>(rows, pageable, total == null ? 0 : total);
    }

    /** Copies the change just written to the application, so an event cannot disagree with it. */
    private void recordEvent(UUID id, ApplicationStatus from, UUID actor) {
        jdbc.update("""
                INSERT INTO merchant_application_events (application_id, version, from_status, to_status, actor_user_id,
                    reason_code, registry_check)
                SELECT id, version, ?, status, ?, reason_code, CASE WHEN status = 'SUBMITTED' THEN registry_check END
                  FROM merchant_applications WHERE id = ?
                """, from == null ? null : from.name(), actor, id);
    }

    private static Application application(ResultSet rs, int row) throws SQLException {
        UUID recommendedBy = rs.getObject("recommended_by", UUID.class);
        UUID invitedBy = rs.getObject("invited_by", UUID.class);
        return new Application(rs.getObject("id", UUID.class),
                new Account(rs.getObject("applicant_user_id", UUID.class), rs.getString("applicant_username")),
                invitedBy == null ? null : new Account(invitedBy, rs.getString("inviter_username")),
                ApplicationStatus.valueOf(rs.getString("status")), rs.getInt("version"),
                new ApplicationDetails(rs.getString("legal_name"), BusinessType.valueOf(rs.getString("business_type")),
                        rs.getString("registration_number"), rs.getString("contact_email"), rs.getString("website"),
                        rs.getString("description")),
                registryCheck(rs), reason(rs),
                recommendedBy == null ? null : new Account(recommendedBy, rs.getString("recommender_username")),
                rs.getObject("merchant_id", UUID.class), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static ReviewReason reason(ResultSet rs) throws SQLException {
        String code = rs.getString("reason_code");
        return code == null ? null : ReviewReason.valueOf(code);
    }

    private static RegistryCheck registryCheck(ResultSet rs) throws SQLException {
        String result = rs.getString("registry_check");
        return result == null ? null : RegistryCheck.valueOf(result);
    }

    private static String name(ReviewReason reasonCode) {
        return reasonCode == null ? null : reasonCode.name();
    }
}
