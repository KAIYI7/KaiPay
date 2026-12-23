package com.lky.kaipay.sharedstate;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SharedStateOutageFilterUnitTest {
    private final SharedStateOutageFilter filter = new SharedStateOutageFilter(new ObjectMapper().findAndRegisterModules());

    private MockHttpServletResponse run(FilterChain chain) throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("POST", "/v1/auth/login"), response, chain);
        return response;
    }

    @Test void anOutageBecomesA503WithoutAnyCookie() throws Exception {
        for (Exception failure : new Exception[]{SharedStateFixtures.outage(), new ServletException(SharedStateFixtures.outage())}) {
            var response = run((request, answer) -> {
                var http = (MockHttpServletResponse) answer;
                http.setHeader("X-Correlation-ID", "kept");
                http.addHeader("Set-Cookie", "JSESSIONID=x");
                http.getOutputStream().write("half an answer".getBytes());
                if (failure instanceof ServletException wrapped) throw wrapped;
                throw (RuntimeException) failure;
            });
            assertThat(response.getStatus()).isEqualTo(503);
            assertThat(response.getHeader("Retry-After")).isEqualTo("5");
            assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
            assertThat(response.getHeader("X-Correlation-ID")).isEqualTo("kept");
            assertThat(response.getHeader("Set-Cookie")).isNull();
            assertThat(response.getContentAsString()).startsWith("{").contains("\"code\":\"TEMPORARILY_UNAVAILABLE\"", "\"path\":\"/v1/auth/login\"")
                    .doesNotContain("half an answer", "Redis", "test outage");
        }
    }
    @Test void anAnswerThatWasSentStaysAsItIs() throws Exception {
        var response = run((request, answer) -> {
            ((MockHttpServletResponse) answer).setStatus(201);
            answer.getOutputStream().write("payment".getBytes());
            answer.flushBuffer();
            throw SharedStateFixtures.outage();
        });
        assertThat(response.getStatus()).isEqualTo(201);
        assertThat(response.getContentAsString()).isEqualTo("payment");
    }
    @Test void otherFailuresPassThrough() {
        assertThatThrownBy(() -> run((request, answer) -> { throw new IllegalStateException("other"); })).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> run((request, answer) -> { throw new ServletException(new IllegalStateException("other")); })).isInstanceOf(ServletException.class);
    }
}
