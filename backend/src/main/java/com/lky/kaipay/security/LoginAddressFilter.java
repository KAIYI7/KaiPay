package com.lky.kaipay.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.common.api.ErrorResponse;
import com.lky.kaipay.common.exception.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpMethod;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/**
 * Refuses a sign-in with the username or password in its address, where they would reach logs and browser histories.
 * Servlet parameters don't tell whether a value came from the address or the body. It runs before the CSRF filter, which
 * can read the parameters, so nothing is checked or counted and the session stays.
 */
final class LoginAddressFilter extends OncePerRequestFilter {
    private final ObjectMapper mapper;
    private final PathPatternRequestMatcher login = PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/auth/login");

    LoginAddressFilter(ObjectMapper mapper) { this.mapper = mapper; }

    @Override protected boolean shouldNotFilter(HttpServletRequest request) { return !login.matches(request); }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                              FilterChain chain) throws ServletException, IOException {
        if (!carriesCredentials(request.getQueryString())) {
            chain.doFilter(request, response);
            return;
        }
        SecurityDiagnostics.record(SecurityDiagnostics.Event.LOGIN_FAILED, null, null);
        response.setStatus(ErrorCode.INVALID_FORM.status().value());
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/json");
        mapper.writeValue(response.getOutputStream(), ErrorResponse.of(ErrorCode.INVALID_FORM,
                "Send the username and password in the request body, not in the address", request.getRequestURI()));
    }

    private static boolean carriesCredentials(String query) {
        if (query == null) return false;
        for (String parameter : query.split("&")) {
            try {
                String name = URLDecoder.decode(parameter.split("=", 2)[0], StandardCharsets.UTF_8);
                if (name.equals("username") || name.equals("password")) return true;
            } catch (IllegalArgumentException unreadable) {
                return true;
            }
        }
        return false;
    }
}
