package com.cezar.orders.payment;

import com.cezar.orders.shared.DomainException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import java.io.IOException;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Tag(name = "Payments")
@RestController
@RequestMapping("/api/v1")
class PaymentController {

    /** The endpoint is open to the internet, so it must not buffer whatever a stranger cares to send. */
    private static final int MAX_BYTES = 64 * 1024;

    record Acknowledgement(PaymentService.Result result) {
    }

    private final PaymentService payments;
    private final WebhookSignature signature;
    private final JsonMapper json;
    private final Validator validator;

    PaymentController(PaymentService payments, WebhookSignature signature, JsonMapper json, Validator validator) {
        this.payments = payments;
        this.signature = signature;
        this.json = json;
        this.validator = validator;
    }

    @Operation(summary = "Payment gateway webhook",
            description = "Authenticated by the X-Signature HMAC header. Safe to deliver more than once.")
    @PostMapping(value = "/webhooks/payments", consumes = MediaType.APPLICATION_JSON_VALUE)
    Acknowledgement webhook(@RequestHeader(name = "X-Signature", required = false) String header,
                            HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (body.length > MAX_BYTES) {
            throw new DomainException(HttpStatus.CONTENT_TOO_LARGE, "PAYLOAD_TOO_LARGE", "Webhooks are limited to 64 KB");
        }
        // The signature covers the raw bytes, so it is checked before anything parses them.
        if (!signature.isValid(header, body)) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "BAD_SIGNATURE", "The webhook signature is not valid");
        }
        return new Acknowledgement(payments.record(parse(body)));
    }

    @Operation(summary = "Payments that could not be applied (admin)",
            description = "Late, duplicate, mismatched or orphan charges: someone has to refund or fix each one.")
    @GetMapping("/payments/review")
    List<PaymentService.ReviewItem> review() {
        return payments.pendingReview();
    }

    private PaymentEvent parse(byte[] body) {
        PaymentEvent event;
        try {
            event = json.readValue(body, PaymentEvent.class);
        } catch (JacksonException e) {
            event = null;
        }
        if (event == null || !validator.validate(event).isEmpty()) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "The body is not a valid payment event");
        }
        return event;
    }
}
