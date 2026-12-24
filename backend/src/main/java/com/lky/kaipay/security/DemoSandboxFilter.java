package com.lky.kaipay.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.common.exception.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/** Counts what a visitor of the public demo does. It comes after the CSRF check, so that no other site can use up a sandbox. */
final class DemoSandboxFilter extends OncePerRequestFilter {
    private final DemoSandboxes sandboxes;
    private final ObjectMapper mapper;

    DemoSandboxFilter(DemoSandboxes sandboxes, ObjectMapper mapper) {
        this.sandboxes = sandboxes;
        this.mapper = mapper;
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                              FilterChain chain) throws ServletException, IOException {
        var visitor = DemoModeFilter.visitor();
        if (visitor != null) {
            switch (sandboxes.use(visitor.id(), DemoModeFilter.ACTIONS.matches(request))) {
                case ALLOWED -> { }
                case ACTIONS_USED_UP -> {
                    DemoModeFilter.refuse(mapper, request, response, ErrorCode.DEMO_ACTIONS_USED_UP,
                            "This sandbox has reached its number of payments, captures and refunds. Start over for a new one");
                    return;
                }
                case ENDED -> {
                    // Like a revoked session: the request goes on without a user, and the ordinary rules answer it.
                    SecurityContextHolder.clearContext();
                    endSession(request);
                }
            }
        }
        chain.doFilter(request, response);
    }

    static void endSession(HttpServletRequest request) {
        try {
            var session = request.getSession(false);
            if (session != null) session.invalidate();
        } catch (IllegalStateException ended) {
            // By another request at the same moment
        }
    }
}
