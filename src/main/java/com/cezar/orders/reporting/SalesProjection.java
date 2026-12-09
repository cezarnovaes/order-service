package com.cezar.orders.reporting;

import com.cezar.orders.messaging.MalformedEventException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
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

    private record Sale(UUID eventId, Instant paidAt, List<Line> lines) {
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
        if (sale != null) {
            transaction.executeWithoutResult(status -> count(sale));
        }
    }

    private void count(Sale sale) {
        if (!firstTime(sale.eventId())) {
            return;
        }
        LocalDate day = LocalDate.ofInstant(sale.paidAt(), ZoneOffset.UTC);
        for (Line line : sale.lines()) {
            jdbc.sql("""
                            insert into daily_product_sales (day, product_id, units, revenue)
                            values (:day, :productId, :units, :revenue)
                            on conflict (day, product_id) do update
                            set units = daily_product_sales.units + excluded.units,
                                revenue = daily_product_sales.revenue + excluded.revenue""")
                    .param("day", day)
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

    /** Kafka keeps messages for a week by default, so nothing this old can be delivered again. */
    @Scheduled(cron = "0 30 3 * * *")
    void forgetOldEvents() {
        jdbc.sql("delete from processed_events where processed_at < now() - interval '30 days'").update();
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
            return new Sale(UUID.fromString(event.required("eventId").asString()),
                    Instant.parse(data.required("paidAt").asString()), lines);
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
