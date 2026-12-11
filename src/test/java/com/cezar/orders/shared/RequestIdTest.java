package com.cezar.orders.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.cezar.orders.payment.WebhookSignature;
import com.cezar.orders.support.IntegrationTest;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class RequestIdTest extends IntegrationTest {

    @Autowired
    WebhookSignature signature;

    private String idOf(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn().getResponse().getHeader("X-Request-Id");
    }

    @Test
    void every_response_names_its_request_and_a_safe_id_from_the_caller_is_kept() throws Exception {
        assertThat(UUID.fromString(idOf(get("/api/v1/products")))).isNotNull();
        assertThat(idOf(get("/api/v1/products").header("X-Request-Id", "proxy-42.a_b"))).isEqualTo("proxy-42.a_b");
    }

    /** It is written into every log line, so a caller must not be able to forge lines or flood them. */
    @Test
    void an_id_that_could_forge_log_lines_is_replaced() throws Exception {
        for (String hostile : new String[] {"a\nFAKE LOG LINE", "x".repeat(65), "<script>", ""}) {
            String id = idOf(get("/api/v1/products").header("X-Request-Id", hostile));
            assertThat(UUID.fromString(id)).isNotNull();
        }
    }

    @Test
    void the_log_lines_of_a_request_carry_its_id(CapturedOutput output) throws Exception {
        String body = """
                {"eventId":"e%1$s","gatewayReference":"c%1$s","orderId":"%2$s","amount":1.00,"occurredAt":"2026-01-01T00:00:00Z"}"""
                .formatted(UUID.randomUUID(), UUID.randomUUID()); // an unknown order: logged as needing review
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        mvc.perform(post("/api/v1/webhooks/payments").contentType(APPLICATION_JSON).content(bytes)
                .header("X-Signature", signature.sign(bytes)).header("X-Request-Id", "trace-me-123"));

        assertThat(output.getAll().lines().filter(line -> line.contains("needs review")))
                .anyMatch(line -> line.contains("[trace-me-123]"));
    }

    /** A refused request is a failure to follow too, a forged webhook above all. */
    @Test
    void a_refused_webhook_or_sign_in_leaves_a_line_with_its_id(CapturedOutput output) throws Exception {
        mvc.perform(post("/api/v1/webhooks/payments").contentType(APPLICATION_JSON).content("{}")
                .header("X-Signature", "t=1,v1=forged").header("X-Request-Id", "forged-77"));
        mvc.perform(post("/api/v1/auth/token").contentType(APPLICATION_JSON)
                .content("{\"email\":\"nobody@example.com\",\"password\":\"wrong password\"}").header("X-Request-Id", "guess-78"));

        assertThat(output.getAll().lines()).anyMatch(line -> line.contains("[forged-77]") && line.contains("signature does not match"));
        assertThat(output.getAll().lines()).anyMatch(line -> line.contains("[guess-78]") && line.contains("Sign-in refused"))
                .noneMatch(line -> line.contains("nobody@example.com"));
    }
}
