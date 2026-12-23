package com.lky.kaipay.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.common.api.ErrorResponse;
import com.lky.kaipay.common.exception.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Map;
import java.util.Set;

/**
 * Owns the request format of accepting an invitation, the one anonymous route that takes a password besides sign-in.
 * It runs before the CSRF filter, which would otherwise read the parameters itself when the header is missing.
 *
 * <ul>
 *   <li>No query string: servlet parameters also come from the address, where a code and password reach logs.</li>
 *   <li>A URL-encoded form only, so the 8 KB form limit applies and multipart is never parsed.</li>
 *   <li>Exactly username, code and password, once each; the CSRF token may also come as a field.</li>
 * </ul>
 * Every refusal is a 4xx written here, never a 500 from the general handler.
 */
final class InvitationFormFilter extends OncePerRequestFilter {
    static final String PATH = "/v1/auth/accept-invitation";
    private static final Set<String> FIELDS = Set.of("username", "code", "password");
    private static final String CSRF_FIELD = "_csrf";

    private final ObjectMapper mapper;
    private final PathPatternRequestMatcher accept = PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, PATH);

    InvitationFormFilter(ObjectMapper mapper) { this.mapper = mapper; }

    @Override protected boolean shouldNotFilter(HttpServletRequest request) { return !accept.matches(request); }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                              FilterChain chain) throws ServletException, IOException {
        if (request.getQueryString() != null) {
            refuse(request, response, ErrorCode.INVALID_FORM, "Send the fields in the request body, not in the address");
            return;
        }
        if (!form(request.getContentType())) {
            refuse(request, response, ErrorCode.UNSUPPORTED_FORM_TYPE, "Send the fields as a URL-encoded form");
            return;
        }
        Map<String, String[]> fields;
        try {
            fields = request.getParameterMap();
        } catch (IllegalStateException unreadable) {
            // Tomcat refuses a form that is too large or badly encoded this way. Its text is not passed on.
            refuse(request, response, ErrorCode.INVALID_FORM, "The form could not be read");
            return;
        }
        for (var field : fields.entrySet()) {
            if (!FIELDS.contains(field.getKey()) && !CSRF_FIELD.equals(field.getKey()) || field.getValue().length != 1) {
                refuse(request, response, ErrorCode.INVALID_FORM, "Send username, code and password once each, and nothing else");
                return;
            }
        }
        if (!fields.keySet().containsAll(FIELDS)) {
            refuse(request, response, ErrorCode.INVALID_FORM, "username, code and password are required");
            return;
        }
        chain.doFilter(request, response);
    }

    private static boolean form(String contentType) {
        try {
            return contentType != null && MediaType.APPLICATION_FORM_URLENCODED.equalsTypeAndSubtype(MediaType.parseMediaType(contentType));
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private void refuse(HttpServletRequest request, HttpServletResponse response, ErrorCode code, String message) throws IOException {
        SecurityDiagnostics.record(SecurityDiagnostics.Event.INVITATION_REFUSED, null, null);
        response.setStatus(code.status().value());
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/json");
        mapper.writeValue(response.getOutputStream(), ErrorResponse.of(code, message, request.getRequestURI()));
    }
}
