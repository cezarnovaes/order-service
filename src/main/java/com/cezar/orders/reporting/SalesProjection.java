package com.cezar.orders.reporting;

import com.cezar.orders.messaging.MalformedEventException;
import com.cezar.orders.shared.BatchedDelete;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Keeps sales per product per day up to date, so the report adds those up instead of
 * joining and aggregating the whole order history. Marking the event and adding its numbers share a transaction,
 * which makes a redelivered event harmless.
 */
@Component
class SalesProjection {

    private record Line(long productId, int quantity, BigDecimal unitPrice) {
    }

    private record Sale(UUID eventId, LocalDate day, List<Line> lines) {
    }

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final TransactionTemplate transaction;

    SalesProjection(JdbcClient jdbc, JsonMapper json, TransactionTemplate transaction) {
        this.jdbc = jdbc;
        this.json = json;
        this.transaction = transaction;
    }

    @KafkaListener(topics = "${app.outbox.topic}")
    void on(String message) {
        Sale sale = parse(message);
        if (sale == null) {
            return;
        }
        try {
            transaction.executeWithoutResult(status -> count(sale));
        } catch (UncategorizedSQLException e) {
            // Spring does not recognise PostgreSQL's lock timeout. A busy row is an outage to wait out, and only those
            // are retried (KafkaConfig): left uncategorized, this sale would go to the dead-letter topic
            if (e.getSQLException() != null && "55P03".equals(e.getSQLException().getSQLState())) {
                throw new CannotAcquireLockException(e.getMessage(), e);
            }
            throw e;
        }
    }

    private void count(Sale sale) {
        if (!firstTime(sale.eventId())) {
            return;
        }
        for (Line line : sale.lines()) {
            jdbc.sql("""
                            insert into daily_product_sales (day, product_id, units, revenue)
                            values (:day, :productId, :units, :revenue)
                            on conflict (day, product_id) do update
                            set units = daily_product_sales.units + excluded.units,
                                revenue = daily_product_sales.revenue + excluded.revenue""")
                    .param("day", sale.day())
                    .param("productId", line.productId())
                    .param("units", line.quantity())
                    .param("revenue", line.unitPrice().multiply(BigDecimal.valueOf(line.quantity())))
                    .update();
        }
    }

    private boolean firstTime(UUID eventId) {
        return jdbc.sql("insert into processed_events (event_id) values (:id) on conflict do nothing")
                .param("id", eventId)
                .update() == 1;
    }

    /** The topic keeps messages for a week (KafkaConfig.RETENTION), so nothing this old can be delivered again. */
    @Scheduled(cron = "0 30 3 * * *")
    void forgetOldEvents() {
        BatchedDelete.olderThan(jdbc, "processed_events", "processed_at", Duration.ofDays(30));
    }

    /** @return null for event types this projection does not care about */
    private Sale parse(String message) {
        try {
            JsonNode event = json.readTree(message);
            if (!"OrderPaid".equals(event.required("type").asString())) {
                return null;
            }
            JsonNode data = event.required("data");
            List<Line> lines = data.required("items").valueStream()
                    .map(SalesProjection::line)
                    .sorted(Comparator.comparingLong(Line::productId)) // same lock order in every consumer
                    .toList();
            // Converted here, so that a date Instant accepts but LocalDate cannot hold counts as malformed too
            LocalDate day = LocalDate.ofInstant(Instant.parse(data.required("paidAt").asString()), ZoneOffset.UTC);
            return new Sale(UUID.fromString(event.required("eventId").asString()), day, lines);
        } catch (RuntimeException e) {
            throw new MalformedEventException(e);
        }
    }

    private static Line line(JsonNode item) {
        JsonNode productId = item.required("productId");
        JsonNode quantity = item.required("quantity");
        JsonNode unitPrice = item.required("unitPrice");
        if (!productId.isIntegralNumber() || !quantity.canConvertToInt() || quantity.asInt() <= 0
                || !unitPrice.isNumber() || unitPrice.decimalValue().signum() <= 0) {
            throw new IllegalArgumentException("Invalid line " + item);
        }
        return new Line(productId.asLong(), quantity.asInt(), unitPrice.decimalValue());
    }
}
