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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

// The expiry job takes any overdue order in the database, so these tests reschedule other orders. That is safe because
// JUnit runs one test at a time here; turning on parallel tests would need @Isolated on this class.
class OrderExpiryTest extends IntegrationTest {

    private static final Caller ADMIN = new Caller(0, true);
    /** The 30-minute window plus the 5-minute grace for late payments: only then does the job cancel. */
    private static final Duration WINDOW_AND_GRACE = Duration.ofMinutes(35);
    /** Comfortably past both. */
    private static final Duration OVERDUE = WINDOW_AND_GRACE.plusMinutes(2);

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
    void an_unpaid_order_gives_its_stock_back_after_the_window_and_the_grace_and_not_before() {
        long product = newProduct("10.00", 5);
        Order order = orderOf(product);

        clock.advance(WINDOW_AND_GRACE.minusMinutes(1));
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

        clock.advance(OVERDUE);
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
        clock.advance(OVERDUE);
        jdbc.sql("update orders set expires_at = now() + interval '1 year' where status = 'PENDING_PAYMENT' and id <> :id")
                .param("id", order.getId()).update(); // other tests' leftovers would only take time

        transaction.executeWithoutResult(status -> {
            // too late: the payment is kept for refund, holding the order's lock until the commit
            assertThat(payments.record(chargeFor(order))).isEqualTo(PaymentService.Result.REVIEW);
            // the job must step around it instead of waiting
            assertThat(CompletableFuture.runAsync(job::run)).succeedsWithin(Duration.ofSeconds(3));
        });

        job.run();
        assertThat(statusOf(order)).isEqualTo(CANCELLED);
        assertThat(stockOf(product)).isEqualTo(1); // given back once, not by both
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

    /** Charged now, in the test's time. */
    private PaymentEvent chargeFor(Order order) {
        return chargeFor(order, clock.instant());
    }

    private static PaymentEvent chargeFor(Order order, Instant chargedAt) {
        String id = UUID.randomUUID().toString();
        return new PaymentEvent("evt_" + id, "ch_" + id, order.getId(), order.getTotal(), chargedAt);
    }

    /**
     * The two tests above, without choreography. Left alone the job always won, so the side that starts a few
     * milliseconds late alternates. Whoever wins, the deadline decides: a late payment is refused, the stock comes back
     * once, and the answer is the same in every round. The order is already overdue, so the payment is refused with or
     * without the row lock; that the lock makes one side wait is proved by the choreographed tests above.
     */
    @Test
    void payment_racing_expiry_ends_the_same_way_whoever_wins() throws Exception {
        for (int round = 0; round < 10; round++) {
            long product = newProduct("10.00", 1);
            Order order = orderOf(product);
            clock.advance(OVERDUE);
            long payLate = round % 2 == 0 ? 50 : 0;
            long expireLate = round % 2 == 0 ? 0 : 50;

            Callable<PaymentService.Result> pay = () -> {
                Thread.sleep(payLate);
                return payments.record(chargeFor(order));
            };
            Callable<PaymentService.Result> expire = () -> {
                Thread.sleep(expireLate);
                job.run();
                return null;
            };
            var attempts = race(List.of(pay, expire));
            job.run(); // if the payment held the lock, the job stepped around the order; the next run cancels it

            assertThat(attempts).allMatch(Attempt::succeeded);
            assertThat(attempts.getFirst().value()).isEqualTo(PaymentService.Result.REVIEW);
            assertThat(statusOf(order)).isEqualTo(CANCELLED);
            assertThat(stockOf(product)).isEqualTo(1);
        }
    }

    /**
     * Charged one second before the deadline, delivered one second before the grace ends, while the job runs. Not a
     * race for the lock: a second before the grace ends the job must not select the order at all, so this checks that
     * the job and the payment draw the line at the same instant, whichever starts first.
     */
    @Test
    void a_payment_made_in_time_is_applied_while_the_job_runs_at_the_end_of_the_grace() throws Exception {
        for (int round = 0; round < 6; round++) {
            long product = newProduct("10.00", 1);
            Order order = orderOf(product);
            Instant chargedAt = order.getExpiresAt().minusSeconds(1);
            clock.advance(WINDOW_AND_GRACE.minusSeconds(1));
            long payLate = round % 2 == 0 ? 50 : 0;
            long expireLate = round % 2 == 0 ? 0 : 50;

            var attempts = race(List.<Callable<PaymentService.Result>>of(() -> {
                Thread.sleep(payLate);
                return payments.record(chargeFor(order, chargedAt));
            }, () -> {
                Thread.sleep(expireLate);
                job.run();
                return null;
            }));

            assertThat(attempts).allMatch(Attempt::succeeded);
            assertThat(attempts.getFirst().value()).isEqualTo(PaymentService.Result.APPLIED);
            assertThat(statusOf(order)).isEqualTo(PAID);
            assertThat(stockOf(product)).isZero();
            clock.reset();
        }
    }

    /** Our side was down at 29:50; the gateway's retry arrives after the deadline. The customer paid in time. */
    @Test
    void a_payment_made_in_time_but_delivered_late_still_counts_within_the_grace() {
        long product = newProduct("10.00", 1);
        Order order = orderOf(product);
        Instant chargedAt = order.getExpiresAt().minusSeconds(10);
        clock.advance(WINDOW_AND_GRACE.minusMinutes(1));

        job.run(); // the job waits for the grace too, whichever runs first
        assertThat(payments.record(chargeFor(order, chargedAt))).isEqualTo(PaymentService.Result.APPLIED);
        assertThat(statusOf(order)).isEqualTo(PAID);
        assertThat(stockOf(product)).isZero();
        // Paid when charged, not when we heard of it: near midnight the report and the settlement file agree on the day
        assertThat(lifecycle.get(order.getId(), ADMIN).getPaidAt()).isEqualTo(chargedAt.truncatedTo(java.time.temporal.ChronoUnit.MICROS));
    }

    @Test
    void a_payment_made_in_time_but_delivered_after_the_grace_is_refused() {
        long product = newProduct("10.00", 1);
        Order order = orderOf(product);
        Instant chargedAt = order.getExpiresAt().minusSeconds(10);
        clock.advance(WINDOW_AND_GRACE.plusSeconds(1));

        assertThat(payments.record(chargeFor(order, chargedAt))).isEqualTo(PaymentService.Result.REVIEW);
        assertThat(reasonFor(order)).isEqualTo("TOO_LATE");
        job.run();
        assertThat(statusOf(order)).isEqualTo(CANCELLED);
        assertThat(stockOf(product)).isEqualTo(1);
    }

    /** Charged at the deadline, within the grace: refused at once, and the order is cancelled when the grace ends. */
    @Test
    void a_payment_charged_after_the_deadline_is_kept_for_refund_and_the_job_cancels_the_order() {
        long product = newProduct("10.00", 1);
        Order order = orderOf(product);
        clock.advance(Duration.ofMinutes(30));

        assertThat(payments.record(chargeFor(order))).isEqualTo(PaymentService.Result.REVIEW);
        assertThat(reasonFor(order)).isEqualTo("TOO_LATE");
        assertThat(statusOf(order)).isEqualTo(OrderStatus.PENDING_PAYMENT);

        clock.advance(Duration.ofMinutes(5));
        job.run();
        assertThat(statusOf(order)).isEqualTo(CANCELLED);
        assertThat(stockOf(product)).isEqualTo(1);
    }

    /** Cancelling returns stock and can fail; the customer's money must be recorded all the same. */
    @Test
    void a_late_payment_is_recorded_even_when_its_order_cannot_be_cancelled() {
        long product = newProduct("10.00", 1);
        Order order = orderOf(product);
        clock.advance(Duration.ofMinutes(31));
        jdbc.sql("update products set stock = 2147483647 where id = :id").param("id", product).update(); // giving back overflows

        assertThat(payments.record(chargeFor(order))).isEqualTo(PaymentService.Result.REVIEW);
        assertThat(reasonFor(order)).isEqualTo("TOO_LATE");

        // Left as it is, this order could never be cancelled, and the overdue gauge other tests read would never be zero
        jdbc.sql("update products set stock = 0 where id = :id").param("id", product).update();
        lifecycle.cancel(order.getId(), ADMIN);
    }

    private String reasonFor(Order order) {
        return jdbc.sql("select review_reason from payments where order_id = :id").param("id", order.getId())
                .query(String.class).single();
    }

    @Test
    void an_order_that_cannot_be_cancelled_does_not_hold_up_the_others() {
        long broken = newProduct("10.00", 1);
        long healthy = newProduct("10.00", 1);
        Order stuck = orderOf(broken);
        clock.advance(Duration.ofSeconds(1)); // the stuck order is the oldest, so it comes first
        Order other = orderOf(healthy);
        clock.advance(OVERDUE);
        // Giving the unit back now overflows the column: one order whose cancellation keeps failing
        jdbc.sql("update products set stock = 2147483647 where id = :id").param("id", broken).update();

        job.run();
        assertThat(statusOf(other)).isEqualTo(CANCELLED);
        assertThat(stockOf(healthy)).isEqualTo(1);
        assertThat(statusOf(stuck)).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(job.oldestOverdueSeconds()).isGreaterThan(60); // what the OrdersNotExpiring alert watches

        jdbc.sql("update products set stock = 0 where id = :id").param("id", broken).update();
        job.run();
        assertThat(statusOf(stuck)).isEqualTo(CANCELLED);
        assertThat(job.oldestOverdueSeconds()).isZero();
    }

    /**
     * Here the order's own row cannot be written, which Hibernate only tries at the flush. Failing at the commit instead
     * would escape the job's handling of that one order.
     */
    @Test
    void an_order_whose_row_cannot_be_saved_does_not_hold_up_the_others() {
        long broken = newProduct("10.00", 1);
        long healthy = newProduct("10.00", 1);
        Order stuck = orderOf(broken);
        clock.advance(Duration.ofSeconds(1));
        Order other = orderOf(healthy);
        clock.advance(OVERDUE);
        jdbc.sql("""
                create function refuse_cancelling() returns trigger language plpgsql as $$
                begin raise exception 'this order cannot be saved'; end $$""").update();
        jdbc.sql("create trigger refuse_cancelling before update on orders for each row when (old.id = '%s') execute function refuse_cancelling()"
                .formatted(stuck.getId())).update();
        try {
            job.run();
            assertThat(statusOf(other)).isEqualTo(CANCELLED);
            assertThat(statusOf(stuck)).isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(stockOf(broken)).isZero(); // the unit given back was rolled back with the rest
        } finally {
            jdbc.sql("drop trigger refuse_cancelling on orders").update();
            jdbc.sql("drop function refuse_cancelling()").update();
        }
        job.run();
        assertThat(statusOf(stuck)).isEqualTo(CANCELLED);
        assertThat(stockOf(broken)).isEqualTo(1);
    }
}
