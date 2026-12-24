package com.lky.kaipay.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.common.api.ErrorResponse;
import com.lky.kaipay.common.exception.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Arrays;

/**
 * Narrows KaiPay to what a visitor of the public demo needs. It is part of the security chain only while the demo mode is
 * on, and only refuses: the ordinary rules still decide everything it lets through. So there is no password sign-in, no
 * invitation, no application, no key and no administrator route, whatever accounts the database holds. It comes before
 * every filter that reads a body or looks anything up.
 */
final class DemoModeFilter extends OncePerRequestFilter {
    static final String START = "/v1/demo/start";
    /** The pages send less than 500 bytes. Payment metadata and the refund reason have no limit of their own. */
    static final int MAX_BODY_BYTES = 2048;
    /** For a session without a visitor. The start page asks for a new token right before it uses it. */
    static final int ANONYMOUS_SESSION_SECONDS = 120;

    static final RequestMatcher ACTIONS = any(HttpMethod.POST, "/v1/payments", "/v1/payments/*/capture", "/v1/payments/*/refunds");
    private static final RequestMatcher ALLOWED = new OrRequestMatcher(ACTIONS,
            any(HttpMethod.GET, "/v1/auth/csrf", "/v1/auth/me", "/v1/payments", "/v1/payments/*", "/v1/payments/*/refunds",
                    "/v1/ledger/balance", "/v1/ledger/journals", "/v1/ledger/journals/*"),
            any(HttpMethod.POST, START, "/v1/auth/logout"));

    private final ObjectMapper mapper;

    DemoModeFilter(ObjectMapper mapper) { this.mapper = mapper; }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                              FilterChain chain) throws ServletException, IOException {
        if (!ALLOWED.matches(request)) {
            refuse(mapper, request, response, ErrorCode.FORBIDDEN, "Not available in this demo");
            return;
        }
        // Browsers and the proxy always say how long a body is.
        if (request.getContentLengthLong() > MAX_BODY_BYTES || request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null) {
            refuse(mapper, request, response, ErrorCode.VALIDATION_FAILED, "The request is too large for this demo");
            return;
        }
        try {
            chain.doFilter(request, response);
        } finally {
            // Anybody can make KaiPay create sessions, by asking for tokens. They must not fill the memory for 20 minutes each.
            var session = request.getSession(false);
            if (session != null && visitor() == null) session.setMaxInactiveInterval(ANONYMOUS_SESSION_SECONDS);
        }
    }

    /** Null if nobody is signed in. */
    static DemoPrincipal visitor() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.getPrincipal() instanceof DemoPrincipal visitor ? visitor : null;
    }

    static void refuse(ObjectMapper mapper, HttpServletRequest request, HttpServletResponse response, ErrorCode code,
                       String message) throws IOException {
        response.setStatus(code.status().value());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setContentType("application/json");
        mapper.writeValue(response.getOutputStream(), ErrorResponse.of(code, message, request.getRequestURI()));
    }

    private static RequestMatcher any(HttpMethod method, String... paths) {
        return new OrRequestMatcher(Arrays.stream(paths)
                .<RequestMatcher>map(path -> PathPatternRequestMatcher.withDefaults().matcher(method, path)).toList());
    }
}
