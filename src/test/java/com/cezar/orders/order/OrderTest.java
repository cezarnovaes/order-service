package com.cezar.orders.order;

import static com.cezar.orders.order.OrderStatus.CANCELLED;
import static com.cezar.orders.order.OrderStatus.PAID;
import static com.cezar.orders.order.OrderStatus.PENDING_PAYMENT;
import static com.cezar.orders.order.OrderStatus.SHIPPED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cezar.orders.shared.DomainException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class OrderTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");

    private static Order order() {
        return Order.place(UUID.randomUUID(), 1, List.of(
                new OrderItem(1, "A", "A", new BigDecimal("0.10"), 3),
                new OrderItem(2, "B", "B", new BigDecimal("19.90"), 2)), NOW, Duration.ofMinutes(30));
    }

    @Test
    void total_is_exact_to_the_cent() {
        assertThat(order().getTotal()).isEqualByComparingTo("40.10");
    }

    @Test
    void starts_unpaid_with_a_deadline() {
        assertThat(order().getStatus()).isEqualTo(PENDING_PAYMENT);
        assertThat(order().getExpiresAt()).isEqualTo(NOW.plusSeconds(1800));
    }

    @ParameterizedTest
    @EnumSource
    void only_these_transitions_exist(OrderStatus from) {
        Set<OrderStatus> expected = switch (from) {
            case PENDING_PAYMENT -> Set.of(PAID, CANCELLED);
            case PAID -> Set.of(SHIPPED);
            case SHIPPED, CANCELLED -> Set.of();
        };
        for (OrderStatus to : OrderStatus.values()) {
            assertThat(from.canBecome(to)).as("%s -> %s", from, to).isEqualTo(expected.contains(to));
        }
    }

    @Test
    void an_unpaid_order_cannot_ship() {
        assertThatThrownBy(() -> order().ship(NOW)).isInstanceOf(DomainException.class).hasMessageContaining("PENDING_PAYMENT");
    }

    @Test
    void a_paid_order_cannot_be_cancelled() {
        Order order = order();
        order.pay(NOW);
        assertThatThrownBy(() -> order.cancel(NOW)).isInstanceOf(DomainException.class);
        assertThat(order.getStatus()).isEqualTo(PAID);
    }
}
