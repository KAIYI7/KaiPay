package com.lky.kaipay.security;

import com.lky.kaipay.common.observability.FailureDiagnostics;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Optional;

/** Revoke sessions when accounts are disabled/deleted, rotated, or their role changes. */
@Slf4j
final class SessionIdentityFilter extends OncePerRequestFilter {
    /** Writes the answer to a request whose user could not be checked. */
    @FunctionalInterface interface Unavailable {
        void answer(HttpServletRequest request, HttpServletResponse response) throws IOException;
    }

    private final DemoIdentityStore identities;
    private final Unavailable unavailable;
    SessionIdentityFilter(DemoIdentityStore identities, Unavailable unavailable) {
        this.identities = identities;
        this.unavailable = unavailable;
    }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                              FilterChain chain) throws ServletException, IOException {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof DemoPrincipal principal) {
            Optional<DemoPrincipal> current;
            try {
                current = identities.findById(principal.id());
            } catch (DataAccessResourceFailureException outage) {
                // Neither a verdict on the user nor on the session: the request goes no further and the session stays.
                log.warn("Signed-in user could not be checked: {}", FailureDiagnostics.summary(outage));
                unavailable.answer(request, response);
                return;
            }
            if (current.isEmpty() || !current.get().enabled()
                    || current.get().credentialVersion() != principal.credentialVersion()
                    || !current.get().role().equals(principal.role())) {
                SecurityDiagnostics.record(SecurityDiagnostics.Event.SESSION_REVOKED, authentication, null);
                SecurityContextHolder.clearContext();
                var session = request.getSession(false);
                if (session != null) session.invalidate();
            }
        }
        chain.doFilter(request, response);
    }
}
