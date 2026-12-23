package com.lky.kaipay.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.security.ClientAddress;
import com.lky.kaipay.security.LoginAdmission;
import com.lky.kaipay.sharedstate.SharedLimits;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * Lets a request to the payer's routes through with the token of a link, whatever else it carries: a cookie gives it
 * nothing. Whether the token belongs to a checkout is decided later, with the same answer as here.
 */
final class PayerFilter extends OncePerRequestFilter {
    static final String AUTHORITY = "PAY_ONE_CHECKOUT";
    private final ObjectMapper mapper;
    private final boolean enabled;
    // Payers behind the development server share one address. At one read every two seconds this serves eight of them.
    private final LoginAdmission admission;
    private final ClientAddress address;

    /** Without the shared count each instance's own count decides, as for API keys: a link can't be guessed either. */
    PayerFilter(CheckoutPage page, ObjectMapper mapper, ClientAddress address, SharedLimits shared) {
        this.enabled = page.enabled();
        this.mapper = mapper;
        this.address = address;
        this.admission = new LoginAdmission(240, 2000, 4, 4096, Duration.ofMinutes(1), shared, "payer", false);
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                              FilterChain chain) throws ServletException, IOException {
        var decision = admission.acquire(address.of(request));
        if (decision.permit() == null) {
            response.setHeader("Retry-After", Long.toString(decision.retryAfterSeconds()));
            IntegrationErrors.write(mapper, response, 429, "RATE_LIMITED");
            return;
        }
        try (var ignored = decision.permit()) {
            var token = enabled ? token(request) : Optional.<CheckoutToken>empty();
            if (token.isEmpty()) {
                IntegrationErrors.write(mapper, response, 404, "CHECKOUT_NOT_FOUND");
                return;
            }
            if (request.getQueryString() != null) {
                IntegrationErrors.write(mapper, response, 400, "INVALID_REQUEST");
                return;
            }
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(token.get(), null,
                    List.of(new SimpleGrantedAuthority(AUTHORITY))));
            SecurityContextHolder.setContext(context);
            chain.doFilter(new WithoutSession(request), response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static Optional<CheckoutToken> token(HttpServletRequest request) {
        var headers = Collections.list(request.getHeaders("Authorization"));
        if (headers.size() != 1 || !headers.getFirst().startsWith("Bearer ")) return Optional.empty();
        return CheckoutToken.read(headers.getFirst().substring("Bearer ".length()));
    }

    /**
     * Spring MVC looks for a session on every request. The one of a cookie beside the token would be kept alive by the
     * payer, and the payer would get an error whenever that session can't be read.
     */
    private static final class WithoutSession extends HttpServletRequestWrapper {
        private WithoutSession(HttpServletRequest request) { super(request); }
        @Override public HttpSession getSession() { return getSession(true); }
        @Override public HttpSession getSession(boolean create) {
            if (create) throw new IllegalStateException("A payer has no session");
            return null;
        }
        @Override public String getRequestedSessionId() { return null; }
        @Override public boolean isRequestedSessionIdValid() { return false; }
    }
}
