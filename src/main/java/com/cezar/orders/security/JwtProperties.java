package com.cezar.orders.security;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** No default secret: outside the demo profile the application refuses to start without one. */
@Validated
@ConfigurationProperties("app.jwt")
record JwtProperties(
        @NotNull @Size(min = 32, message = "set JWT_SECRET to at least 32 characters") String secret,
        @NotNull Duration ttl) {
}
