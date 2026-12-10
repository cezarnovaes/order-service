package com.cezar.orders.order;

import static com.cezar.orders.order.OrderStatus.CANCELLED;
import static com.cezar.orders.order.OrderStatus.PAID;
import static org.assertj.core.api.Assertions.assertThat;

import com.cezar.orders.order.PlaceOrder.Line;
import com.cezar.orders.payment.PaymentEvent;
import com.cezar.orders.payment.PaymentService;
import com.cezar.orders.security.Caller;
import com.cezar.orders.support.IntegrationTest;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

@Isolated("The expiry job takes any overdue order in the database, so these tests reschedule other orders and must run alone")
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
    @Autowired
    TransactionTemplate transaction;
    @Autowired
    EntityManager entityManager;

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

    @Test
    void an_order_being_paid_right_now_is_left_alone() throws Exception {
        long product = newProduct("10.00", 1);
        Order order = orderOf(product);
        clock.advance(Duration.ofMinutes(31));
        jdbc.sql("update orders set expires_at = now() + interval '1 year' where status = 'PENDING_PAYMENT' and id <> :id")
                .param("id", order.getId()).update(); // other tests' leftovers would only take time

        transaction.executeWithoutResult(status -> {
            payments.record(chargeFor(order));
            // the payment holds the order's lock; the job must step around it instead of waiting
            assertThat(CompletableFuture.runAsync(job::run)).succeedsWithin(Duration.ofSeconds(3));
        });

        job.run();
        assertThat(statusOf(order)).isEqualTo(PAID);
        assertThat(stockOf(product)).isZero();
    }

    @Test
    void a_payment_that_arrives_during_the_cancellation_waits_and_goes_to_review() throws Exception {
        long product = newProduct("10.00", 1);
        Order order = orderOf(product);

        var payment = transaction.execute(status -> {
            lifecycle.cancel(order.getId(), ADMIN);
            entityManager.flush();
            var waiting = CompletableFuture.supplyAsync(() -> payments.record(chargeFor(order)));
            assertThat(waiting).failsWithin(Duration.ofMillis(500)); // still waiting for the lock
            return waiting;
        });

        assertThat(payment.get(5, TimeUnit.SECONDS)).isEqualTo(PaymentService.Result.REVIEW);
        assertThat(statusOf(order)).isEqualTo(CANCELLED);
        assertThat(stockOf(product)).isEqualTo(1);
    }

    private static PaymentEvent chargeFor(Order order) {
        String id = UUID.randomUUID().toString();
        return new PaymentEvent("evt_" + id, "ch_" + id, order.getId(), order.getTotal(), Instant.now());
    }

    /** The two tests above, without choreography: whoever wins, the books must balance. */
    @RepeatedTest(5)
    void payment_racing_expiry_never_loses_money_or_stock() throws Exception {
        long product = newProduct("10.00", 1);
        Order order = orderOf(product);
        clock.advance(Duration.ofMinutes(31));

        Callable<PaymentService.Result> pay = () ->
                payments.record(chargeFor(order));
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
