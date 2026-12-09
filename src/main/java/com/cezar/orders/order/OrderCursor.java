package com.cezar.orders.order;

import com.cezar.orders.shared.DomainException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/** A position in the order list. Opaque to clients, so the sort key can change later. */
record OrderCursor(Instant createdAt, UUID id) {

    /** Instant goes much further than PostgreSQL's timestamps do. */
    private static final Instant LATEST = Instant.parse("9999-12-31T00:00:00Z");

    String encode() {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((createdAt + "|" + id).getBytes(StandardCharsets.UTF_8));
    }

    static OrderCursor decode(String text) {
        try {
            String[] parts = new String(Base64.getUrlDecoder().decode(text), StandardCharsets.UTF_8).split("\\|");
            Instant createdAt = Instant.parse(parts[0]);
            if (createdAt.isBefore(Instant.EPOCH) || createdAt.isAfter(LATEST)) {
                throw new IllegalArgumentException("Out of range");
            }
            return new OrderCursor(createdAt, UUID.fromString(parts[1]));
        } catch (RuntimeException e) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "INVALID_CURSOR", "The cursor is not valid");
        }
    }
}
