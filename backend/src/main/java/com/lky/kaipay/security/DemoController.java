package com.lky.kaipay.security;

import com.lky.kaipay.common.api.ErrorResponse;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.merchant.service.MerchantLifecycleService;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.Attribution;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/** The one way into the public demo: a new merchant and user for each visitor, without a name, address or password. */
@RestController
@ConditionalOnBooleanProperty("kaipay.demo.enabled")
class DemoController {
    /** BCrypt never produces it, so no password matches it. The visitor's session is the only way in. */
    static final String NO_PASSWORD = "!";

    private final DemoSandboxes sandboxes;
    private final DemoIdentityStore identities;
    private final MerchantLifecycleService merchants;
    private final ClientAddress address;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final SecurityContextRepository contexts = new HttpSessionSecurityContextRepository();

    DemoController(DemoSandboxes sandboxes, DemoIdentityStore identities, MerchantLifecycleService merchants,
                   ClientAddress address, JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.sandboxes = sandboxes;
        this.identities = identities;
        this.merchants = merchants;
        this.address = address;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * Creates a sandbox and signs the visitor in to it. A visitor who already has one gets a new one and leaves the old
     * one; if there is no place for a new one, they keep the old one.
     */
    @PostMapping(DemoModeFilter.START)
    ResponseEntity<ErrorResponse> start(HttpServletRequest request, HttpServletResponse response) {
        var current = DemoModeFilter.visitor();
        UUID previous = current == null ? null : current.id();
        // The CSRF check has found this session, but another start, or the end of the visitor's sandbox, may have ended it since.
        var place = sandboxes.start(ClientAddress.visitor(address.of(request)), request.getRequestedSessionId(), previous);
        if (place == DemoSandboxes.REPEATED) {
            return ResponseEntity.status(ErrorCode.FORBIDDEN.status()).body(ErrorResponse.of(ErrorCode.FORBIDDEN,
                    "This session has already started a sandbox", request.getRequestURI()));
        }
        if (place.user() == null) {
            SecurityDiagnostics.record(SecurityDiagnostics.Event.DEMO_REFUSED, null, null);
            boolean full = place.refusal() == DemoSandboxes.Refusal.FULL;
            ErrorCode code = full ? ErrorCode.DEMO_FULL : ErrorCode.DEMO_VISITOR_LIMIT;
            return ResponseEntity.status(code.status())
                    .header(HttpHeaders.RETRY_AFTER, Long.toString(place.retryAfterSeconds()))
                    .body(ErrorResponse.of(code, full ? "All places in the demo are taken; try again later"
                            : "Too many sandboxes were started from your network; try again later", request.getRequestURI()));
        }
        try {
            signIn(transactions.execute(status -> create(place.user())), request, response);
        } catch (RuntimeException failure) {
            // If only the sign-in failed, the shop stays in the database, but nobody can reach it.
            sandboxes.cancel(place.user());
            throw failure;
        }
        if (previous != null) sandboxes.end(previous);
        SecurityDiagnostics.record(SecurityDiagnostics.Event.DEMO_STARTED,
                SecurityContextHolder.getContext().getAuthentication(), null);
        return ResponseEntity.noContent().build();
    }

    private DemoPrincipal create(UUID user) {
        jdbc.update("INSERT INTO demo_users (id, username, password_hash, role) VALUES (?, ?, ?, 'MERCHANT')",
                user, "demo-" + user, NO_PASSWORD);
        var merchant = merchants.create("Demo shop " + ThreadLocalRandom.current().nextInt(1000, 10000),
                new Attribution(user.toString(), "DEMO_SANDBOX"));
        identities.addMembership(user, merchant.merchantId());
        return identities.findById(user).orElseThrow().withoutPassword();
    }

    /** A new session with a new ID and a new CSRF token, so nothing of an earlier one, or of an earlier sandbox, is left in it. */
    private void signIn(DemoPrincipal visitor, HttpServletRequest request, HttpServletResponse response) {
        DemoSandboxFilter.endSession(request);
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(visitor, null, visitor.getAuthorities()));
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
    }
}
