package com.cezar.orders.payment;

import com.cezar.orders.security.Caller;
import com.cezar.orders.shared.DomainException;
import io.micrometer.core.instrument.MeterRegistry;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.util.List;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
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

    record Resolution(@NotBlank @Size(max = 500) String resolution) {
    }

    private final PaymentService payments;
    private final PaymentReview review;
    private final WebhookSignature signature;
    private final JsonMapper json;
    private final Validator validator;
    private final MeterRegistry metrics;

    PaymentController(PaymentService payments, PaymentReview review, WebhookSignature signature,
                      JsonMapper json, Validator validator, MeterRegistry metrics) {
        this.payments = payments;
        this.review = review;
        this.signature = signature;
        this.json = json;
        this.validator = validator;
        this.metrics = metrics;
        for (PaymentService.Result result : PaymentService.Result.values()) {
            metrics.counter("payments.received", "result", result.name()); // at zero, so charts and alerts have a series from the start
        }
    }

    @Operation(summary = "Payment gateway webhook",
            description = "Authenticated by the X-Signature HMAC header. Safe to deliver more than once. "
                    + "In the demo, GET /api/v1/demo/webhook returns a body and its signature to paste here.")
    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(mediaType = "application/json",
            schema = @Schema(type = "string"), examples = @ExampleObject("""
                    {"eventId":"evt_1","gatewayReference":"ch_1","orderId":"01980000-0000-7000-8000-000000000000",
                    "amount":19.90,"occurredAt":"2026-01-01T12:00:00Z"}""")))
    @PostMapping(value = "/webhooks/payments", consumes = MediaType.APPLICATION_JSON_VALUE)
    Acknowledgement webhook(@RequestHeader(name = "X-Signature", required = false) String header,
                            HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (body.length > MAX_BYTES) {
            throw new DomainException(HttpStatus.CONTENT_TOO_LARGE, "PAYLOAD_TOO_LARGE", "Webhooks are limited to 64 KB");
        }
        // The signature covers the raw bytes, so it is checked before anything parses them.
        if (!signature.isValid(header, body)) {
            // Either the secret was rotated on one side only, or someone is trying to fake payments
            LoggerFactory.getLogger(PaymentController.class).warn("Webhook refused: the signature does not match");
            throw new DomainException(HttpStatus.UNAUTHORIZED, "BAD_SIGNATURE", "The webhook signature is not valid");
        }
        PaymentService.Result result = payments.record(parse(body));
        metrics.counter("payments.received", "result", result.name()).increment();
        return new Acknowledgement(result);
    }

    @Operation(summary = "Payments that could not be applied (admin)",
            description = "Late, duplicate, mismatched or orphan charges: someone has to refund or fix each one.")
    @GetMapping("/payments/review")
    List<PaymentReview.Item> review(@RequestParam(defaultValue = "" + Long.MAX_VALUE) long before,
                                    @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return review.open(before, limit);
    }

    @Operation(summary = "Take a payment off the review list, saying what was done about it (admin)")
    @PostMapping("/payments/{id}/resolve")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void resolve(@PathVariable long id, @Valid @RequestBody Resolution body, Authentication authentication) {
        review.resolve(id, Caller.of(authentication).accountId(), body.resolution());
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
