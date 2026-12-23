package com.lky.kaipay.sharedstate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.common.api.ErrorResponse;
import com.lky.kaipay.common.exception.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/** Around Spring Session's filter, whose own reads and saves happen where no exception handler of KaiPay sees them. */
final class SharedStateOutageFilter extends OncePerRequestFilter {
    private final ObjectMapper mapper;

    SharedStateOutageFilter(ObjectMapper mapper) { this.mapper = mapper; }

    @Override protected boolean shouldNotFilterErrorDispatch() { return false; }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            chain.doFilter(request, response);
        } catch (SharedStateUnavailableException outage) {
            answer(request, response);
        } catch (ServletException failure) {
            if (!(failure.getCause() instanceof SharedStateUnavailableException)) throw failure;
            answer(request, response);
        }
    }

    private void answer(HttpServletRequest request, HttpServletResponse response) throws IOException {
        // Spring Session saves once more after the answer was sent. An exception now would cut the connection, and the
        // client could lose the answer to a committed payment. RedisAccess has counted the failure.
        if (response.isCommitted()) return;
        response.resetBuffer();
        // Neither a cookie for a session that was not stored, nor the removal of one that may still exist.
        response.setHeader("Set-Cookie", null);
        byte[] body = mapper.writeValueAsBytes(ErrorResponse.of(ErrorCode.TEMPORARILY_UNAVAILABLE,
                "KaiPay is temporarily unavailable; try again in a few seconds", request.getRequestURI()));
        response.setStatus(ErrorCode.TEMPORARILY_UNAVAILABLE.status().value());
        response.setHeader("Retry-After", "5");
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/json");
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }
}
