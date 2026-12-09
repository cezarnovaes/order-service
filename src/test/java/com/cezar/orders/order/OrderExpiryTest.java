package com.cezar.orders.order;

import static com.cezar.orders.order.OrderStatus.CANCELLED;
import static com.cezar.orders.order.OrderStatus.PAID;
import static org.assertj.core.api.Assertions.assertThat;

import com.cezar.orders.order.PlaceOrder.Line;
import com.cezar.orders.payment.PaymentEvent;
import com.cezar.orders.payment.PaymentService;
import com.cezar.orders.security.Caller;
import com.cezar.orders.support.IntegrationTest;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class OrderExpiryTest extends IntegrationTest {

    private static final Caller ADMIN = new Caller(0, true);

    @Autowired
    PlaceOrder placeOrder;
    @Autowired
    OrderLifecycle lifecycle;
    @Autowired
    OrderExpiryJob job;
    @Autowired
    PaymentService payments;

    private Order orderOf(long product) {
        return placeOrder.place(newCustomer(), UUID.randomUUID().toString(), List.of(new Line(product, 1))).order();
    }

    private OrderStatus statusOf(Order order) {
        return lifecycle.get(order.getId(), ADMIN).getStatus();
    }

    @Test
    void an_unpaid_order_gives_its_stock_back_after_the_window_and_not_before() {
        long product = newProduct("10.00", 5);
        Order order = orderOf(product);

        clock.advance(Duration.ofMinutes(29));
        job.run();
        assertThat(stockOf(product)).isEqualTo(4);

        clock.advance(Duration.ofMinutes(2));
        job.run();
        assertThat(stockOf(product)).isEqualTo(5);
        assertThat(statusOf(order)).isEqualTo(CANCELLED);
    }

    @Test
    void several_instances_return_each_unit_once() throws Exception {
        long product = newProduct("10.00", 30);
        for (int i = 0; i < 30; i++) {
            orderOf(product);
        }
        assertThat(stockOf(product)).isZero();

        clock.advance(Duration.ofMinutes(31));
        Callable<Void> instance = () -> {
            job.run();
            return null;
        };
        assertThat(race(Collections.nCopies(8, instance))).allMatch(Attempt::succeeded);

        job.run(); // an instance may have stopped early because the rest was locked by others
        assertThat(stockOf(product)).isEqualTo(30);
    }

    /** The money arrives in the same instant the order expires. Either may win, but the books must balance. */
    @RepeatedTest(15)
    void payment_racing_expiry_never_loses_money_or_stock() throws Exception {
        long product = newProduct("10.00", 1);
        Order order = orderOf(product);
        clock.advance(Duration.ofMinutes(31));
        String id = UUID.randomUUID().toString();

        Callable<PaymentService.Result> pay = () ->
                payments.record(new PaymentEvent("evt_" + id, "ch_" + id, order.getId(), order.getTotal(), Instant.now()));
        Callable<PaymentService.Result> expire = () -> {
            job.run();
            return null;
        };
        var attempts = race(List.of(pay, expire));

        assertThat(attempts).allMatch(Attempt::succeeded);
        if (attempts.getFirst().value() == PaymentService.Result.APPLIED) {
            assertThat(statusOf(order)).isEqualTo(PAID);
            assertThat(stockOf(product)).isZero();
        } else {
            assertThat(attempts.getFirst().value()).isEqualTo(PaymentService.Result.REVIEW);
            assertThat(statusOf(order)).isEqualTo(CANCELLED);
            assertThat(stockOf(product)).isEqualTo(1);
        }
    }
}
