package com.cezar.orders.reporting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.oneOf;
import static org.mockito.Mockito.mock;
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
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.kafka.autoconfigure.KafkaConnectionDetails;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.support.TransactionTemplate;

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
    @Autowired
    TransactionTemplate transaction;
    @Autowired
    DefaultErrorHandler errors;
    @Autowired
    KafkaListenerEndpointRegistry listeners;
    @Autowired
    MeterRegistry metrics;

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
        String today = LocalDate.now(ZoneOffset.UTC).toString(); // the report may start a day later if midnight passes
        pay(placeOrder.place(newCustomer(), "a", List.of(new Line(product, 3), new Line(other, 1))).order());
        placeOrder.place(newCustomer(), "b", List.of(new Line(product, 50))); // never paid, must not count
        relay.drain();

        await().atMost(Duration.ofSeconds(20)).until(() -> salesOf(product).units() > 0);
        assertThat(salesOf(product).units()).isEqualTo(3);
        assertThat(salesOf(product).revenue()).isEqualByComparingTo("37.50");

        String tomorrow = LocalDate.parse(today).plusDays(1).toString();
        mvc.perform(get("/api/v1/reports/sales").param("from", today).param("to", tomorrow).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.days[0].day").value(is(oneOf(today, tomorrow))));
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

    private static String paid(String eventId, String... items) {
        return paidAt("2026-01-01T00:00:00Z", eventId, items);
    }

    private static String paidAt(String paidAt, String eventId, String... items) {
        return """
                {"eventId":"%s","type":"OrderPaid","data":{"paidAt":"%s","items":[%s]}}"""
                .formatted(eventId, paidAt, String.join(",", items));
    }

    private static String item(long product, String quantity, String price) {
        return "{\"productId\":%d,\"quantity\":%s,\"unitPrice\":%s}".formatted(product, quantity, price);
    }

    /** One key means one partition, so the good event is always queued behind the bad ones. */
    @Test
    void messages_that_can_never_work_are_set_aside_and_do_not_block_the_queue() {
        long product = newProduct("10.00", 10);
        String key = UUID.randomUUID().toString();
        List<String> hopeless = List.of(
                "not json " + key,
                paid(UUID.randomUUID().toString(), item(product, "1", "null")),
                paid(UUID.randomUUID().toString(), item(product, "1", "\"cheap\"")),
                paid(UUID.randomUUID().toString(), item(product, "-5", "10.00")),
                paid(UUID.randomUUID().toString(), item(Long.MAX_VALUE, "1", "10.00")), // no such product
                // a moment Instant accepts but a date cannot hold
                paidAt("+1000000000-01-01T00:00:00Z", UUID.randomUUID().toString(), item(product, "1", "10.00")));
        hopeless.forEach(message -> kafka.send("orders.events", key, message));
        kafka.send("orders.events", key, paid(UUID.randomUUID().toString(), item(product, "1", "10.00")));

        await().atMost(Duration.ofSeconds(20)).until(() -> salesOf(product).units() > 0);
        assertThat(salesOf(product).units()).isEqualTo(1);

        Set<String> setAside = new HashSet<>();
        try (var consumer = new KafkaConsumer<>(Map.of(
                "bootstrap.servers", String.join(",", connection.getBootstrapServers()),
                "group.id", UUID.randomUUID().toString(),
                "auto.offset.reset", "earliest"), new StringDeserializer(), new StringDeserializer())) {
            consumer.subscribe(List.of("orders.events-dlt"));
            await().atMost(Duration.ofSeconds(20)).until(() -> {
                consumer.poll(Duration.ofMillis(500)).forEach(m -> setAside.add(m.value()));
                return setAside.containsAll(hopeless);
            });
        }
    }

    /** If the event were marked as handled although its numbers were not added, a retry would skip it. */
    @Test
    void an_event_counts_completely_or_not_at_all() {
        long product = newProduct("10.00", 10);
        String eventId = UUID.randomUUID().toString();

        assertThatThrownBy(() -> projection.on(paid(eventId, item(product, "1", "10.00"), item(Long.MAX_VALUE, "1", "10.00"))))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(salesOf(product).units()).isZero();

        projection.on(paid(eventId, item(product, "1", "10.00")));
        assertThat(salesOf(product).units()).isEqualTo(1);
    }

    @Test
    void a_database_that_is_stuck_only_delays_the_count() throws Exception {
        long product = newProduct("10.00", 10);
        projection.on(paid(UUID.randomUUID().toString(), item(product, "1", "10.00")));

        transaction.executeWithoutResult(status -> {
            jdbc.sql("select units from daily_product_sales where product_id = :id for update").param("id", product).query(Long.class).single();
            kafka.send("orders.events", "k", paid(UUID.randomUUID().toString(), item(product, "1", "10.00")));
            pause(Duration.ofSeconds(7)); // longer than the consumer's lock timeout, so its first attempt fails
        });

        await().atMost(Duration.ofSeconds(30)).until(() -> salesOf(product).units() == 2);
    }

    /**
     * The test above covers the errors a message can cause. Here, every kind of failure the listener can meet: our
     * side failing is retried, whatever form it takes; the message, or a bug nobody foresaw, is set aside.
     */
    @Test
    void trouble_on_our_side_is_retried_and_trouble_with_the_message_is_set_aside() {
        var container = listeners.getListenerContainers().iterator().next();
        var sqlState = (java.util.function.Function<String, java.sql.SQLException>) state -> new java.sql.SQLException("x", state);
        Map<RuntimeException, Boolean> setAsideFor = new java.util.LinkedHashMap<>();
        setAsideFor.put(new CannotAcquireLockException("row locked"), false);
        setAsideFor.put(new org.springframework.dao.DataAccessResourceFailureException("database down"), false);
        setAsideFor.put(new org.springframework.transaction.CannotCreateTransactionException("no connection"), false);
        setAsideFor.put(new org.springframework.dao.QueryTimeoutException("statement timeout"), false);
        setAsideFor.put(new org.springframework.jdbc.BadSqlGrammarException("table missing mid-deploy", "x", sqlState.apply("42P01")), false);
        setAsideFor.put(new org.springframework.dao.PermissionDeniedDataAccessException("grant lost", null), false);
        setAsideFor.put(new org.springframework.jdbc.UncategorizedSQLException("read-only after failover", "x", sqlState.apply("25006")), false);
        setAsideFor.put(new com.cezar.orders.messaging.MalformedEventException(new IllegalArgumentException("unreadable")), true);
        setAsideFor.put(new DataIntegrityViolationException("value the database rejects"), true);
        setAsideFor.put(new org.springframework.dao.DuplicateKeyException("constraint"), true);
        setAsideFor.put(new IllegalStateException("a bug nobody foresaw"), true);

        long offset = 1_000;
        for (var entry : setAsideFor.entrySet()) {
            double dead = metrics.counter("events.dead").count();
            var record = new ConsumerRecord<>("orders.events", 0, offset++, "k", "{}");
            boolean setAside = errors.handleOne(new ListenerExecutionFailedException("failed", entry.getKey()),
                    record, mock(Consumer.class), container);
            assertThat(setAside).as(entry.getKey().getMessage()).isEqualTo(entry.getValue());
            assertThat(metrics.counter("events.dead").count()).as(entry.getKey().getMessage()).isEqualTo(dead + (setAside ? 1 : 0));
        }
    }

    /** The consumer forgets handled events after 30 days, which is only safe if Kafka forgets them sooner. */
    @Test
    void the_topic_keeps_events_for_less_time_than_the_consumer_remembers_them() throws Exception {
        try (var admin = AdminClient.create(Map.of("bootstrap.servers", String.join(",", connection.getBootstrapServers())))) {
            var topic = new ConfigResource(ConfigResource.Type.TOPIC, "orders.events");
            var retention = admin.describeConfigs(List.of(topic)).all().get().get(topic).get("retention.ms");
            assertThat(Duration.ofMillis(Long.parseLong(retention.value()))).isEqualTo(Duration.ofDays(7)).isLessThan(Duration.ofDays(30));
            // set on the topic itself: the broker default happens to be a week too, but it is not ours to rely on
            assertThat(retention.source()).isEqualTo(ConfigEntry.ConfigSource.DYNAMIC_TOPIC_CONFIG);

            // Dead letters wait for a fix and a replay: kept a month, which the consumer still remembers
            var deadLetters = new ConfigResource(ConfigResource.Type.TOPIC, "orders.events-dlt");
            var kept = admin.describeConfigs(List.of(deadLetters)).all().get().get(deadLetters).get("retention.ms");
            assertThat(Duration.ofMillis(Long.parseLong(kept.value()))).isEqualTo(Duration.ofDays(30));
        }
    }

    private static void pause(Duration time) {
        try {
            Thread.sleep(time);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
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
