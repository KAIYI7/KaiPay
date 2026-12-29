package com.lky.kaipay.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.common.api.ErrorResponse;
import com.lky.kaipay.common.exception.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.http.HttpMethod;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Constructed only inside the security chain, after CSRF and before form login. Signing in and accepting an invitation
 * share one budget: both can lead to password hashing, and one budget keeps the limit of concurrent hashes.
 */
final class LoginAdmissionFilter extends OncePerRequestFilter {
    private final LoginAdmission admission;
    private final ClientAddress address;
    private final ObjectMapper mapper;
    // Match the same servlet path semantics as formLogin, including a deployed context path.
    private final RequestMatcher limited = new OrRequestMatcher(
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/auth/login"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, InvitationFormFilter.PATH));

    LoginAdmissionFilter(LoginAdmission admission, ClientAddress address, ObjectMapper mapper) {
        this.admission = admission; this.address = address; this.mapper = mapper;
    }
    @Override protected boolean shouldNotFilter(HttpServletRequest request) { return !limited.matches(request); }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                              FilterChain chain) throws ServletException, IOException {
        var decision = admission.acquire(address.of(request));
        if (decision.permit() == null) {
            SecurityDiagnostics.record(SecurityDiagnostics.Event.LOGIN_ADMISSION_DENIED, null, null);
            // Failed identity switching must not preserve a previous logged-in principal.
            SecurityContextHolder.clearContext();
            var session = request.getSession(false);
            if (session != null) session.invalidate();
            response.setStatus(ErrorCode.RATE_LIMITED.status().value());
            response.setHeader("Retry-After", Long.toString(decision.retryAfterSeconds()));
            response.setHeader("Cache-Control", "no-store");
            response.setContentType("application/json");
            mapper.writeValue(response.getOutputStream(), ErrorResponse.of(ErrorCode.RATE_LIMITED,
                    "Temporarily unavailable; try again later", request.getRequestURI()));
            return;
        }
        try (var permit = decision.permit()) {
            chain.doFilter(request, response);
            // The database could not be reached, so this attempt tested no password.
            if (response.getStatus() == ErrorCode.TEMPORARILY_UNAVAILABLE.status().value()) permit.giveBack();
        }
    }
}
