package com.cezar.orders.reporting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cezar.orders.order.Order;
import com.cezar.orders.order.PlaceOrder;
import com.cezar.orders.order.PlaceOrder.Line;
import com.cezar.orders.outbox.OutboxRelay;
import com.cezar.orders.payment.PaymentEvent;
import com.cezar.orders.payment.PaymentService;
import com.cezar.orders.support.IntegrationTest;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.kafka.autoconfigure.KafkaConnectionDetails;
import org.springframework.kafka.core.KafkaTemplate;

class SalesProjectionTest extends IntegrationTest {

    @Autowired
    PlaceOrder placeOrder;
    @Autowired
    PaymentService payments;
    @Autowired
    OutboxRelay relay;
    @Autowired
    SalesProjection projection;
    @Autowired
    KafkaTemplate<String, String> kafka;
    @Autowired
    KafkaConnectionDetails connection;

    private record Sales(long units, BigDecimal revenue) {
    }

    private Sales salesOf(long product) {
        return jdbc.sql("select coalesce(sum(units), 0) as units, coalesce(sum(revenue), 0) as revenue from daily_product_sales where product_id = :id")
                .param("id", product)
                .query(Sales.class)
                .single();
    }

    private Order pay(Order order) {
        String id = UUID.randomUUID().toString();
        payments.record(new PaymentEvent("e" + id, "c" + id, order.getId(), order.getTotal(), Instant.now()));
        return order;
    }

    @Test
    void a_paid_order_travels_through_kafka_into_the_report() throws Exception {
        long product = newProduct("12.50", 100);
        long other = newProduct("1.00", 100);
        pay(placeOrder.place(newCustomer(), "a", List.of(new Line(product, 3), new Line(other, 1))).order());
        placeOrder.place(newCustomer(), "b", List.of(new Line(product, 50))); // never paid, must not count
        relay.drain();

        await().atMost(Duration.ofSeconds(20)).until(() -> salesOf(product).units() > 0);
        assertThat(salesOf(product).units()).isEqualTo(3);
        assertThat(salesOf(product).revenue()).isEqualByComparingTo("37.50");

        String today = LocalDate.now(ZoneOffset.UTC).toString();
        mvc.perform(get("/api/v1/reports/sales").param("from", today).param("to", today).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.days[0].day").value(today));
    }

    @Test
    void a_redelivered_event_is_counted_once() {
        long product = newProduct("10.00", 10);
        Order order = pay(placeOrder.place(newCustomer(), "a", List.of(new Line(product, 2))).order());
        String payload = jdbc.sql("select payload from outbox where type = 'OrderPaid' and aggregate_id = :id")
                .param("id", order.getId()).query(String.class).single();

        projection.on(payload);
        projection.on(payload);

        assertThat(salesOf(product).units()).isEqualTo(2);
    }

    @Test
    void a_message_nobody_understands_is_set_aside_and_does_not_block_the_queue() {
        long product = newProduct("10.00", 10);
        String key = UUID.randomUUID().toString(); // one key, one partition: the good event is behind the bad one
        kafka.send("orders.events", key, "poison " + key);
        kafka.send("orders.events", key, """
                {"eventId":"%s","type":"OrderPaid","data":{"paidAt":"2026-01-01T00:00:00Z",
                 "items":[{"productId":%d,"sku":"x","quantity":1,"unitPrice":10.00}]}}""".formatted(UUID.randomUUID(), product));

        await().atMost(Duration.ofSeconds(20)).until(() -> salesOf(product).units() == 1);
        try (var consumer = new KafkaConsumer<>(Map.of(
                "bootstrap.servers", String.join(",", connection.getBootstrapServers()),
                "group.id", UUID.randomUUID().toString(),
                "auto.offset.reset", "earliest"), new StringDeserializer(), new StringDeserializer())) {
            consumer.subscribe(List.of("orders.events-dlt"));
            await().atMost(Duration.ofSeconds(20)).until(() -> {
                for (var message : consumer.poll(Duration.ofMillis(500))) {
                    if (message.value().equals("poison " + key)) {
                        return true;
                    }
                }
                return false;
            });
        }
    }

    @Test
    void a_backwards_or_endless_period_is_refused() throws Exception {
        mvc.perform(get("/api/v1/reports/sales").param("from", "2026-02-01").param("to", "2026-01-01").with(admin()))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/reports/sales").param("from", "2020-01-01").param("to", "2026-01-01").with(admin()))
                .andExpect(status().isBadRequest());
    }
}
