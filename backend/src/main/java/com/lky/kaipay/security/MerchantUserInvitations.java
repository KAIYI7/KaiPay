package com.lky.kaipay.security;

import com.lky.kaipay.common.api.BoundedPageRequest;
import com.lky.kaipay.common.exception.ConflictException;
import com.lky.kaipay.common.exception.EntityNotFoundException;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.common.exception.InvalidStateTransitionException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * An administrator invites a merchant user, and the person sets their own password with a one-time setup code. An
 * invitation is not an account: only accepting it creates one, always a MERCHANT without a merchant. Administrators are
 * still created with the operator command only, so one administrator cannot make a second one and approve alone.
 *
 * <p>The setup code is returned once, by {@link #invite}. Only its SHA-256 is stored, and it is never logged.
 */
@Service
public class MerchantUserInvitations {

    /** Lower case only, so two invited names cannot differ only by case; no '@', so nobody types an email address. */
    static final Pattern USERNAME = Pattern.compile("[a-z0-9._-]{3,50}");
    static final String REFUSED = "This username and setup code don't match an open invitation. "
            + "Check both, or ask an administrator for a new code";
    private static final Pattern CODE = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern CODE_SEPARATORS = Pattern.compile("[\\s-]");
    private static final String TAKEN = "This username is no longer available. Ask an administrator for a new invitation";
    private static final String SELECT = """
            SELECT i.id, i.username, i.invited_by, inviter.username AS inviter_username, i.created_at, i.expires_at,
                   i.closed_at, i.cancelled_by, canceller.username AS canceller_username, i.user_id,
                   CASE WHEN i.status = 'OPEN' AND i.expires_at <= clock_timestamp() THEN 'EXPIRED' ELSE i.status END
                       AS shown_status
              FROM merchant_user_invitations i
              JOIN demo_users inviter ON inviter.id = i.invited_by
              LEFT JOIN demo_users canceller ON canceller.id = i.cancelled_by
            """;

    private final ResourceAccess access;
    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final TransactionTemplate transactions;
    private final SecureRandom random = new SecureRandom();

    public MerchantUserInvitations(ResourceAccess access, JdbcTemplate jdbc, PasswordEncoder encoder,
                                   PlatformTransactionManager transactionManager) {
        this.access = access;
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.transactions = new TransactionTemplate(transactionManager);
        // The checks after a lock or a conflict wait must see what the other transaction committed: each statement
        // needs a fresh snapshot, as READ COMMITTED gives. Stated here and below, so a global default can't change it.
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** EXPIRED is shown for an open invitation past its expiry, whether or not the row is marked yet. */
    public enum Status { OPEN, ACCEPTED, CANCELLED, EXPIRED }

    public record Account(UUID userId, String username) {}

    /** userId is the account that accepting created. */
    public record Invitation(UUID invitationId, String username, Status status, Account invitedBy, Instant createdAt,
                             Instant expiresAt, Instant closedAt, Account cancelledBy, UUID userId) {}

    /** The only answer that ever carries the setup code. */
    public record CreatedInvitation(Invitation invitation, String setupCode) {}

    @Transactional(readOnly = true)
    public Page<Invitation> invitations(int page, int size) {
        admin();
        if (page > 100) {
            throw new InvalidRequestException(ErrorCode.PAGE_OUT_OF_RANGE, "Page must not exceed 100");
        }
        Pageable pageable = BoundedPageRequest.of(page, size);
        Long total = jdbc.queryForObject("SELECT count(*) FROM merchant_user_invitations", Long.class);
        List<Invitation> rows = jdbc.query(SELECT + " ORDER BY i.created_at DESC, i.id LIMIT ? OFFSET ?",
                MerchantUserInvitations::invitation, size, pageable.getOffset());
        return new PageImpl<>(rows, pageable, total == null ? 0 : total);
    }

    /** Valid for 24 hours by the database clock. A username with an open invitation or an account is refused. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CreatedInvitation invite(String username) {
        UUID admin = admin();
        if (username == null || !USERNAME.matcher(username).matches()) {
            throw new InvalidRequestException(ErrorCode.INVALID_USERNAME, "username must be 3 to 50 characters of a-z, 0-9, '.', '_' and '-'");
        }
        // An expired invitation must not block its username. The statement's own time keeps closed_at >= expires_at.
        jdbc.update("""
                UPDATE merchant_user_invitations SET status = 'EXPIRED', closed_at = statement_timestamp()
                 WHERE username = ? AND status = 'OPEN' AND expires_at <= statement_timestamp()
                """, username);
        byte[] code = new byte[16];
        random.nextBytes(code);
        UUID id = UUID.randomUUID();
        int inserted = jdbc.update("""
                INSERT INTO merchant_user_invitations (id, username, code_hash, status, invited_by, created_at, expires_at)
                VALUES (?, ?, ?, 'OPEN', ?, statement_timestamp(), statement_timestamp() + interval '24 hours')
                ON CONFLICT (username) WHERE status = 'OPEN' DO NOTHING
                """, id, username, sha256(code), admin);
        if (inserted == 0) {
            throw new ConflictException(ErrorCode.INVITATION_ALREADY_OPEN, "There is already an open invitation for " + username
                    + ". Cancel it first to make a new code");
        }
        // Checked after the insert: that waited for any acceptance of this name still running, so its account is
        // visible now, and this transaction rolls back instead of leaving an invitation nobody can accept.
        if (accountExists(username)) {
            throw new ConflictException(ErrorCode.USERNAME_TAKEN, "An account named " + username + " already exists");
        }
        return new CreatedInvitation(get(id), format(code));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Invitation cancel(UUID id) {
        UUID admin = admin();
        String status = jdbc.queryForList("SELECT status FROM merchant_user_invitations WHERE id = ? FOR UPDATE",
                String.class, id).stream().findFirst().orElseThrow(() -> new EntityNotFoundException(ErrorCode.INVITATION_NOT_FOUND, "Invitation not found"));
        if (!"OPEN".equals(status)) {
            throw new ConflictException(ErrorCode.INVITATION_CLOSED, "The invitation is already " + status);
        }
        int cancelled = jdbc.update("""
                UPDATE merchant_user_invitations SET status = 'CANCELLED', cancelled_by = ?, closed_at = statement_timestamp()
                 WHERE id = ? AND status = 'OPEN' AND expires_at > statement_timestamp()
                """, admin, id);
        if (cancelled == 0) {
            throw new ConflictException(ErrorCode.INVITATION_EXPIRED, "The invitation has expired");
        }
        return get(id);
    }

    /**
     * Creates the account and closes the invitation in one transaction. Every mismatch gets the same answer, and the
     * password is checked first, so a weak one never uses the code up. Hashing the password happens outside the
     * transaction and only after the code matched.
     */
    public void accept(String username, String code, String password) {
        try {
            if (!PasswordRules.acceptable(password)) {
                throw new InvalidRequestException(ErrorCode.PASSWORD_NOT_ACCEPTED, "The password must have " + PasswordRules.DESCRIPTION);
            }
            byte[] hash = codeHash(code);
            if (hash == null || username == null || !USERNAME.matcher(username).matches()) {
                throw refused();
            }
            UUID id = jdbc.queryForList("""
                    SELECT id FROM merchant_user_invitations
                     WHERE code_hash = ? AND username = ? AND status = 'OPEN' AND expires_at > clock_timestamp()
                    """, UUID.class, hash, username).stream().findFirst().orElseThrow(MerchantUserInvitations::refused);
            String passwordHash = encoder.encode(password);
            transactions.executeWithoutResult(transaction -> create(id, username, passwordHash));
        } catch (RuntimeException failure) {
            SecurityDiagnostics.record(SecurityDiagnostics.Event.INVITATION_REFUSED, null, null);
            throw failure;
        }
        SecurityDiagnostics.record(SecurityDiagnostics.Event.INVITATION_ACCEPTED, null, null);
    }

    private void create(UUID invitation, String username, String passwordHash) {
        // The lock decides between two acceptances of one code, and between accepting and cancelling.
        var current = jdbc.query("SELECT username, status FROM merchant_user_invitations WHERE id = ? FOR UPDATE",
                (rs, row) -> List.of(rs.getString("username"), rs.getString("status")), invitation);
        if (current.isEmpty() || !current.get(0).equals(List.of(username, "OPEN"))) {
            throw refused();
        }
        if (accountExists(username)) {
            throw new ConflictException(ErrorCode.USERNAME_UNAVAILABLE, TAKEN);
        }
        UUID user = UUID.randomUUID();
        // R1: always a merchant user, enabled, without a merchant. The role is not taken from the request.
        int inserted = jdbc.update("""
                INSERT INTO demo_users (id, username, password_hash, role) VALUES (?, ?, ?, 'MERCHANT')
                ON CONFLICT (username) DO NOTHING
                """, user, username, passwordHash);
        if (inserted == 0) {
            throw new ConflictException(ErrorCode.USERNAME_UNAVAILABLE, TAKEN);
        }
        int closed = jdbc.update("""
                UPDATE merchant_user_invitations SET status = 'ACCEPTED', user_id = ?, closed_at = statement_timestamp()
                 WHERE id = ? AND status = 'OPEN' AND expires_at > statement_timestamp()
                """, user, invitation);
        if (closed == 0) {
            // It expired while this request waited; the account insert is rolled back with it.
            throw refused();
        }
    }

    private boolean accountExists(String username) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM demo_users WHERE lower(username) = lower(?))", Boolean.class, username));
    }

    private Invitation get(UUID id) {
        return jdbc.query(SELECT + " WHERE i.id = ?", MerchantUserInvitations::invitation, id).stream().findFirst()
                .orElseThrow(() -> new EntityNotFoundException(ErrorCode.INVITATION_NOT_FOUND, "Invitation not found"));
    }

    private UUID admin() {
        access.admin();
        return access.principal().id();
    }

    private static InvalidStateTransitionException refused() {
        return new InvalidStateTransitionException(ErrorCode.INVITATION_REFUSED, REFUSED);
    }

    /** Spaces, hyphens and capitals don't matter. Null for anything that cannot be a code. */
    static byte[] codeHash(String code) {
        if (code == null || code.length() > 100) return null;
        String digits = CODE_SEPARATORS.matcher(code).replaceAll("").toLowerCase(java.util.Locale.ROOT);
        return CODE.matcher(digits).matches() ? sha256(HexFormat.of().parseHex(digits)) : null;
    }

    /** 32 hexadecimal digits in groups of four. */
    static String format(byte[] code) {
        String digits = HexFormat.of().formatHex(code);
        StringBuilder grouped = new StringBuilder();
        for (int i = 0; i < digits.length(); i += 4) {
            if (i > 0) grouped.append('-');
            grouped.append(digits, i, i + 4);
        }
        return grouped.toString();
    }

    private static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by every Java platform", impossible);
        }
    }

    private static Invitation invitation(ResultSet rs, int row) throws SQLException {
        UUID cancelledBy = rs.getObject("cancelled_by", UUID.class);
        var closedAt = rs.getTimestamp("closed_at");
        return new Invitation(rs.getObject("id", UUID.class), rs.getString("username"),
                Status.valueOf(rs.getString("shown_status")),
                new Account(rs.getObject("invited_by", UUID.class), rs.getString("inviter_username")),
                rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("expires_at").toInstant(),
                closedAt == null ? null : closedAt.toInstant(),
                cancelledBy == null ? null : new Account(cancelledBy, rs.getString("canceller_username")),
                rs.getObject("user_id", UUID.class));
    }
}
