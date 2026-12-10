package com.cezar.orders.order;

import com.cezar.orders.shared.DomainException;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;

@Entity
@Table(name = "orders")
public class Order {

    @Id
    private UUID id;

    @Column(nullable = false, updatable = false)
    private long customerId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private OrderStatus status;

    @Column(nullable = false, updatable = false)
    private BigDecimal total;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false, updatable = false)
    private Instant expiresAt;

    private Instant paidAt;

    private Instant closedAt;

    /** Null until saved, which is also how Spring Data knows this is an insert although the id is already set. */
    @Version
    private Integer version;

    @OneToMany(mappedBy = "order", cascade = CascadeType.PERSIST)
    @OrderBy("productId")
    private List<OrderItem> items = new ArrayList<>();

    protected Order() {
    }

    static Order place(UUID id, long customerId, List<OrderItem> items, Instant now, Duration paymentWindow) {
        Order order = new Order();
        order.id = id;
        order.customerId = customerId;
        order.status = OrderStatus.PENDING_PAYMENT;
        order.createdAt = now;
        order.expiresAt = now.plus(paymentWindow);
        order.total = items.stream().map(OrderItem::subtotal).reduce(BigDecimal.ZERO, BigDecimal::add);
        items.forEach(item -> {
            item.attachTo(order);
            order.items.add(item);
        });
        return order;
    }

    void pay(Instant now) {
        become(OrderStatus.PAID);
        paidAt = now.truncatedTo(ChronoUnit.MICROS); // as PostgreSQL stores it, so the event and the row agree on the day
    }

    void ship(Instant now) {
        become(OrderStatus.SHIPPED);
        closedAt = now.truncatedTo(ChronoUnit.MICROS);
    }

    void cancel(Instant now) {
        become(OrderStatus.CANCELLED);
        closedAt = now.truncatedTo(ChronoUnit.MICROS);
    }

    private void become(OrderStatus target) {
        if (!status.canBecome(target)) {
            throw new DomainException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    "An order that is " + status + " cannot become " + target);
        }
        status = target;
    }

    public UUID getId() {
        return id;
    }

    public long getCustomerId() {
        return customerId;
    }

    public OrderStatus getStatus() {
        return status;
    }

    public BigDecimal getTotal() {
        return total;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getPaidAt() {
        return paidAt;
    }

    public List<OrderItem> getItems() {
        return Collections.unmodifiableList(items);
    }
}
