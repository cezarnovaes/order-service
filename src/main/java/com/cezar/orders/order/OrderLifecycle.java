package com.cezar.orders.order;

import com.cezar.orders.catalog.StockService;
import com.cezar.orders.security.Caller;
import com.cezar.orders.shared.DomainException;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Everything that happens to an existing order. Lock order is always: the order row, then stock rows by id. */
@Service
@Transactional
public class OrderLifecycle {

    public enum PaymentOutcome { APPLIED, UNKNOWN_ORDER, AMOUNT_MISMATCH, ORDER_CANCELLED, ALREADY_PAID }

    private final OrderRepository orders;
    private final StockService stock;
    private final OrderEvents events;
    private final JdbcClient jdbc;
    private final Clock clock;

    OrderLifecycle(OrderRepository orders, StockService stock, OrderEvents events, JdbcClient jdbc, Clock clock) {
        this.orders = orders;
        this.stock = stock;
        this.events = events;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Never throws for a business reason: the money already moved, so the caller has to record the outcome. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentOutcome applyPayment(UUID orderId, BigDecimal amount) {
        Order order = orders.findForUpdate(orderId).orElse(null);
        if (order == null) {
            return PaymentOutcome.UNKNOWN_ORDER;
        }
        return switch (order.getStatus()) {
            case CANCELLED -> PaymentOutcome.ORDER_CANCELLED;
            case PAID, SHIPPED -> PaymentOutcome.ALREADY_PAID;
            case PENDING_PAYMENT -> {
                if (order.getTotal().compareTo(amount) != 0) {
                    yield PaymentOutcome.AMOUNT_MISMATCH;
                }
                order.pay(clock.instant());
                events.publish("OrderPaid", order);
                yield PaymentOutcome.APPLIED;
            }
        };
    }

    public Order cancel(UUID orderId, Caller caller) {
        Order order = locked(orderId);
        requireAccess(order, caller);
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

    /**
     * Cancels one unpaid order past its deadline. SKIP LOCKED lets several instances share the work, and
     * steps around an order whose payment is being applied right now.
     *
     * @return false when there is nothing left to expire
     */
    public boolean expireNext() {
        Optional<UUID> due = jdbc.sql("""
                        select id from orders
                        where status = 'PENDING_PAYMENT' and expires_at <= :now
                        order by expires_at limit 1
                        for update skip locked""")
                .param("now", Timestamp.from(clock.instant()))
                .query(UUID.class)
                .optional();
        due.map(this::locked).ifPresent(this::cancelAndRestock);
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
