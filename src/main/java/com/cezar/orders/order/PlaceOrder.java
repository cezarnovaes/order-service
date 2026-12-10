package com.cezar.orders.order;

import com.cezar.orders.catalog.StockService;
import com.cezar.orders.shared.DomainException;
import com.cezar.orders.shared.Hashing;
import com.cezar.orders.shared.UuidV7;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Creates an order exactly once per Idempotency-Key and never sells stock that is not there. */
@Service
public class PlaceOrder {

    public record Line(long productId, int quantity) {
    }

    /** @param replayed true when this key had already produced the order */
    public record Result(Order order, boolean replayed) {
    }

    private record PreviousRequest(String fingerprint, UUID orderId) {
    }

    private final OrderRepository orders;
    private final StockService stock;
    private final OrderEvents events;
    private final JdbcClient jdbc;
    private final OrderProperties properties;
    private final Clock clock;

    PlaceOrder(OrderRepository orders, StockService stock, OrderEvents events, JdbcClient jdbc,
               OrderProperties properties, Clock clock) {
        this.orders = orders;
        this.stock = stock;
        this.events = events;
        this.jdbc = jdbc;
        this.properties = properties;
        this.clock = clock;
    }

    @Transactional
    public Result place(long customerId, String idempotencyKey, List<Line> lines) {
        // Sorted by product id: merges repeated products, makes the fingerprint independent of line order,
        // and locks stock rows in one global order so concurrent carts cannot deadlock.
        SortedMap<Long, Integer> cart = new TreeMap<>();
        lines.forEach(line -> cart.merge(line.productId(), line.quantity(), Math::addExact));
        String fingerprint = Hashing.sha256(cart.toString());

        // PostgreSQL keeps microseconds; truncating keeps the value equal before and after a round trip.
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        UUID orderId = UuidV7.at(now);
        if (!claimKey(customerId, idempotencyKey, fingerprint, orderId)) {
            return replay(customerId, idempotencyKey, fingerprint);
        }

        refuseHoarding(customerId);

        List<OrderItem> items = new ArrayList<>();
        cart.forEach((productId, quantity) -> {
            var reserved = stock.reserve(productId, quantity);
            items.add(new OrderItem(productId, reserved.sku(), reserved.name(), reserved.price(), quantity));
        });
        // Taken again after the reservations, which can wait on hot products, so the customer gets the whole payment
        // window. The order is still dated a moment before its commit: someone paging through the list right then
        // can miss it on a page already read, and sees it on the next refresh
        Instant placedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Order order = orders.save(Order.place(orderId, customerId, items, placedAt, properties.paymentWindow()));
        events.publish("OrderPlaced", order);
        return new Result(order, false);
    }

    /**
     * The primary key does the work. A concurrent duplicate blocks on this insert until the first
     * request finishes: if that one commits we get zero rows, if it rolls back we take over.
     */
    private boolean claimKey(long customerId, String key, String fingerprint, UUID orderId) {
        return jdbc.sql("""
                        insert into order_requests (customer_id, idempotency_key, fingerprint, order_id)
                        values (:customerId, :key, :fingerprint, :orderId)
                        on conflict do nothing""")
                .param("customerId", customerId)
                .param("key", key)
                .param("fingerprint", fingerprint)
                .param("orderId", orderId)
                .update() == 1;
    }

    /** Unpaid orders hold stock for nothing. It limits orders, not units, and simultaneous requests may slip past by a few. */
    private void refuseHoarding(long customerId) {
        if (properties.maxUnpaid() > 0
                && orders.countUnpaid(customerId) >= properties.maxUnpaid()) {
            throw new DomainException(HttpStatus.CONFLICT, "TOO_MANY_UNPAID_ORDERS", "Pay or cancel an order before placing another");
        }
    }

    private Result replay(long customerId, String key, String fingerprint) {
        PreviousRequest previous = jdbc.sql("""
                        select fingerprint, order_id from order_requests
                        where customer_id = :customerId and idempotency_key = :key""")
                .param("customerId", customerId)
                .param("key", key)
                .query(PreviousRequest.class)
                .single();
        if (!previous.fingerprint().equals(fingerprint)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_CONTENT, "IDEMPOTENCY_KEY_REUSED",
                    "This Idempotency-Key was already used for a different order");
        }
        return new Result(orders.findWithItems(previous.orderId()).orElseThrow(), true);
    }
}
