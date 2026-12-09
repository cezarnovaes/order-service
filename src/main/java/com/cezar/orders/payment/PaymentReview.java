package com.cezar.orders.payment;

import com.cezar.orders.shared.DomainException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The to-do list of payments that could not be applied. Somebody refunds or fixes each one and says what was done. */
@Service
class PaymentReview {

    record Item(long id, String gatewayReference, UUID orderId, BigDecimal amount, String reason, Instant occurredAt) {
    }

    private final JdbcClient jdbc;

    PaymentReview(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Newest first; pass the last id of one page as {@code before} to get the next. */
    List<Item> open(long before, int limit) {
        return jdbc.sql("""
                        select id, gateway_reference, order_id, amount, review_reason, occurred_at from payments
                        where status = 'REVIEW' and resolved_at is null and id < :before
                        order by id desc limit :limit""")
                .param("before", before)
                .param("limit", limit)
                .query((rs, n) -> new Item(rs.getLong("id"), rs.getString("gateway_reference"),
                        rs.getObject("order_id", UUID.class), rs.getBigDecimal("amount"), rs.getString("review_reason"),
                        rs.getTimestamp("occurred_at").toInstant()))
                .list();
    }

    @Transactional
    void resolve(long id, long resolvedBy, String resolution) {
        int resolved = jdbc.sql("""
                        update payments set resolved_at = now(), resolved_by = :by, resolution = :resolution
                        where id = :id and status = 'REVIEW' and resolved_at is null""")
                .param("id", id)
                .param("by", resolvedBy)
                .param("resolution", resolution)
                .update();
        if (resolved == 0) {
            throw DomainException.notFound("Open review item");
        }
    }
}
