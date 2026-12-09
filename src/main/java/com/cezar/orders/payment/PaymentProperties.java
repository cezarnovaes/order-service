package com.cezar.orders.payment;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("app.payment")
record PaymentProperties(
        @NotNull @Size(min = 32, message = "set PAYMENT_WEBHOOK_SECRET to at least 32 characters") String webhookSecret,
        @NotNull Duration tolerance) {
}
