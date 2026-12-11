package com.cezar.orders.order;

import com.cezar.orders.catalog.StockService;
import com.cezar.orders.security.Caller;
import com.cezar.orders.shared.DomainException;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Everything that happens to an existing order. Lock order is always: the order row, then stock rows by id. */
@Service
@Transactional
public class OrderLifecycle {

    public enum PaymentOutcome { APPLIED, UNKNOWN_ORDER, AMOUNT_MISMATCH, ORDER_CANCELLED, ALREADY_PAID, TOO_LATE }

    private final OrderRepository orders;
    private final StockService stock;
    private final OrderEvents events;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final Duration grace;

    OrderLifecycle(OrderRepository orders, StockService stock, OrderEvents events, JdbcClient jdbc, Clock clock,
                   OrderProperties properties) {
        this.orders = orders;
        this.stock = stock;
        this.events = events;
        this.jdbc = jdbc;
        this.clock = clock;
        this.grace = properties.latePaymentGrace();
    }

    /**
     * Never throws for a business reason: the money already moved, so the caller has to record the outcome.
     * <p>
     * The deadline is judged by when the gateway charged the customer (it signs that time), so a payment made in time
     * still counts if our side was down when it first arrived. It must arrive within the grace, which the expiry job
     * also waits for. A payment charged too late, or arriving too late, is refused (TOO_LATE) and the order is left for
     * the job to cancel: cancelling returns stock and can fail, and the money must be recorded even then. Both rules use
     * the same times as the job, so on one machine the answer never depends on which ran first. Across instances each
     * reads its own clock: if they disagree by a second, a payment arriving in the grace's last second can find the order
     * already cancelled, and is kept for a refund (ORDER_CANCELLED). NTP keeps that under a second (docs/cases.md).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentOutcome applyPayment(UUID orderId, BigDecimal amount, Instant chargedAt) {
        Order order = orders.findForUpdate(orderId).orElse(null);
        if (order == null) {
            return PaymentOutcome.UNKNOWN_ORDER;
        }
        return switch (order.getStatus()) {
            case CANCELLED -> PaymentOutcome.ORDER_CANCELLED;
            case PAID, SHIPPED -> PaymentOutcome.ALREADY_PAID;
            case PENDING_PAYMENT -> {
                boolean chargedInTime = chargedAt.isBefore(order.getExpiresAt());
                boolean arrivedInTime = clock.instant().isBefore(order.getExpiresAt().plus(grace)); // the job's condition
                if (!chargedInTime || !arrivedInTime) {
                    yield PaymentOutcome.TOO_LATE; // the order stays as it is; the expiry job cancels it
                }
                if (order.getTotal().compareTo(amount) != 0) {
                    yield PaymentOutcome.AMOUNT_MISMATCH;
                }
                order.pay(chargedAt); // the day the customer paid, as the settlement file will say, not when we heard of it
                events.publish("OrderPaid", order);
                yield PaymentOutcome.APPLIED;
            }
        };
    }

    public Order cancel(UUID orderId, Caller caller) {
        // Checked before locking, so that someone else's request cannot hold this order's row even for a moment.
        // Plain SQL, not the entity: loading it now would leave a copy in Hibernate's cache that the locking read
        // below would not refresh
        long owner = jdbc.sql("select customer_id from orders where id = :id").param("id", orderId).query(Long.class)
                .optional().orElseThrow(() -> DomainException.notFound("Order"));
        if (!caller.admin() && owner != caller.accountId()) {
            throw DomainException.notFound("Order");
        }
        Order order = locked(orderId);
        cancelAndRestock(order);
        return order;
    }

    public Order ship(UUID orderId) {
        Order order = locked(orderId);
        order.ship(clock.instant());
        events.publish("OrderShipped", order);
        return order;
    }

    @Transactional(readOnly = true)
    public Order get(UUID orderId, Caller caller) {
        Order order = orders.findWithItems(orderId).orElseThrow(() -> DomainException.notFound("Order"));
        requireAccess(order, caller);
        return order;
    }

    /** An overdue order that could not be cancelled. Its transaction is rolled back; the caller moves on. */
    public static class ExpiryFailure extends RuntimeException {

        private final UUID orderId;

        ExpiryFailure(UUID orderId, RuntimeException cause) {
            super("Could not expire order " + orderId, cause);
            this.orderId = orderId;
        }

        public UUID orderId() {
            return orderId;
        }
    }

    /**
     * Cancels one unpaid order past its deadline and the grace. SKIP LOCKED lets several instances share the work, and
     * steps around an order whose payment is being applied right now.
     *
     * @param skip orders that already failed in this run, so that one broken order cannot stop all the others
     * @return false when there is nothing left to expire
     * @throws ExpiryFailure naming the order, when that one order cannot be cancelled
     */
    public boolean expireNext(Set<UUID> skip) {
        Optional<UUID> due = jdbc.sql("""
                        select id from orders
                        where status = 'PENDING_PAYMENT' and expires_at <= :cutoff and id <> all(cast(:skip as uuid[]))
                        order by expires_at limit 1
                        for update skip locked""")
                .param("cutoff", Timestamp.from(clock.instant().minus(grace))) // a payment made in time may still be on its way
                .param("skip", skip.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}")))
                .query(UUID.class)
                .optional();
        due.ifPresent(id -> {
            try {
                cancelAndRestock(locked(id));
                orders.flush(); // a failure at commit would escape the catch and lose the order's id
            } catch (RuntimeException e) {
                throw new ExpiryFailure(id, e);
            }
        });
        return due.isPresent();
    }

    private void cancelAndRestock(Order order) {
        order.cancel(clock.instant());
        order.getItems().forEach(item -> stock.release(item.getProductId(), item.getQuantity())); // sorted by product id
        events.publish("OrderCancelled", order);
    }

    private Order locked(UUID orderId) {
        return orders.findForUpdate(orderId).orElseThrow(() -> DomainException.notFound("Order"));
    }

    /** Someone else's order answers exactly like a missing one, so ids cannot be probed. */
    private static void requireAccess(Order order, Caller caller) {
        if (!caller.admin() && order.getCustomerId() != caller.accountId()) {
            throw DomainException.notFound("Order");
        }
    }
}
