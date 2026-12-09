package com.cezar.orders.order;

import com.cezar.orders.outbox.Outbox;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Component;

/** The public event contract. Consumers depend on these shapes, not on the entities. */
@Component
class OrderEvents {

    record Line(long productId, String sku, int quantity, BigDecimal unitPrice) {
    }

    record OrderData(long customerId, BigDecimal total, Instant paidAt, List<Line> items) {
    }

    private final Outbox outbox;

    OrderEvents(Outbox outbox) {
        this.outbox = outbox;
    }

    void publish(String type, Order order) {
        List<Line> lines = order.getItems().stream()
                .map(i -> new Line(i.getProductId(), i.getSku(), i.getQuantity(), i.getUnitPrice()))
                .toList();
        outbox.append(type, order.getId(), new OrderData(order.getCustomerId(), order.getTotal(), order.getPaidAt(), lines));
    }
}
