package com.cezar.orders.shared;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class BodyLimitFilterTest {

    @Test
    void a_body_without_a_declared_length_can_still_be_read_as_text_after_the_check() throws Exception {
        MockHttpServletRequest chunked = new MockHttpServletRequest("POST", "/api/v1/auth/token") {
            @Override
            public long getContentLengthLong() {
                return -1; // sent in chunks, so the filter reads it first
            }
        };
        chunked.setCharacterEncoding("UTF-8");
        chunked.setContent("{\"name\":\"Conceição\"}".getBytes(StandardCharsets.UTF_8));
        AtomicReference<String> seen = new AtomicReference<>();

        new BodyLimitFilter((request, response, handler, error) -> null).doFilter(chunked, new MockHttpServletResponse(),
                (request, response) -> seen.set(((HttpServletRequest) request).getReader().readLine()));

        assertThat(seen.get()).isEqualTo("{\"name\":\"Conceição\"}");
    }
}
