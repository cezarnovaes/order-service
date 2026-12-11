package com.cezar.orders.payment;

import com.cezar.orders.shared.DomainException;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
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
    private final Clock clock;

    PaymentReview(JdbcClient jdbc, Clock clock, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.clock = clock;
        // A WARN line and a list nobody opens are not enough: this is a customer's money
        Gauge.builder("payments.review.oldest.seconds", this, PaymentReview::oldestOpenSeconds)
                .description("How long the oldest unresolved payment has waited for a refund or a fix; zero when the list is empty")
                .register(metrics);
    }

    /** Reads only the open items, through the partial index payments_review_idx; the list is short by nature. */
    double oldestOpenSeconds() {
        return jdbc.sql("""
                        select coalesce(extract(epoch from :now - min(received_at)), 0) from payments
                        where status = 'REVIEW' and resolved_at is null""")
                .param("now", Timestamp.from(clock.instant()))
                .query(Double.class)
                .single();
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
