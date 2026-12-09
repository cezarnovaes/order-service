package com.cezar.orders.order;

import java.util.Set;

public enum OrderStatus {
    PENDING_PAYMENT, PAID, SHIPPED, CANCELLED;

    public boolean canBecome(OrderStatus target) {
        Set<OrderStatus> allowed = switch (this) {
            case PENDING_PAYMENT -> Set.of(PAID, CANCELLED);
            case PAID -> Set.of(SHIPPED);
            case SHIPPED, CANCELLED -> Set.of();
        };
        return allowed.contains(target);
    }
}
