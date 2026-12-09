package com.cezar.orders.payment;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** "This charge succeeded", as told by the payment gateway. */
public record PaymentEvent(
        @NotBlank @Size(max = 100) String eventId,
        @NotBlank @Size(max = 100) String gatewayReference,
        @NotNull UUID orderId,
        @NotNull @Positive @Digits(integer = 12, fraction = 2) BigDecimal amount,
        @NotNull Instant occurredAt) {
}
