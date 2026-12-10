package com.cezar.orders.payment;

import com.cezar.orders.order.OrderLifecycle;
import com.cezar.orders.order.OrderLifecycle.PaymentOutcome;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Records every payment the gateway reports, once. A payment that cannot be applied (late, wrong amount,
 * duplicate, unknown order) is kept for review instead of rejected: the customer was already charged, and
 * answering with an error would only make the gateway retry for ever while the money goes unnoticed.
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    public enum Result {
        APPLIED, REVIEW, DUPLICATE,
        /** The gateway says two different things about one charge. Only the first is recorded; somebody has to ask it. */
        CONFLICT
    }

    private record Charge(String gatewayReference, UUID orderId, BigDecimal amount) {

        boolean matches(PaymentEvent event) {
            return gatewayReference.equals(event.gatewayReference()) && orderId.equals(event.orderId())
                    && amount.compareTo(event.amount()) == 0;
        }
    }

    private final JdbcClient jdbc;
    private final OrderLifecycle orders;

    PaymentService(JdbcClient jdbc, OrderLifecycle orders) {
        this.jdbc = jdbc;
        this.orders = orders;
    }

    @Transactional
    public Result record(PaymentEvent event) {
        // Fast path. When two deliveries race, the unique keys on the insert below decide.
        List<Charge> known = recorded(event);
        if (!known.isEmpty()) {
            return repeated(event, known);
        }
        PaymentOutcome outcome = orders.applyPayment(event.orderId(), event.amount(), event.occurredAt());
        boolean applied = outcome == PaymentOutcome.APPLIED;
        int inserted = jdbc.sql("""
                        insert into payments (event_id, gateway_reference, order_id, amount, status, review_reason, occurred_at)
                        values (:eventId, :reference, :orderId, :amount, :status, :reason, :occurredAt)
                        on conflict do nothing""")
                .param("eventId", event.eventId())
                .param("reference", event.gatewayReference())
                .param("orderId", event.orderId())
                .param("amount", event.amount())
                .param("status", applied ? "APPLIED" : "REVIEW")
                .param("reason", applied ? null : outcome.name())
                .param("occurredAt", Timestamp.from(event.occurredAt()))
                .update();
        if (inserted == 0 && applied) {
            // One charge raced to pay two orders. Roll back; the gateway's retry will be seen as a conflict.
            throw new IllegalStateException("Charge " + event.gatewayReference() + " was already used for another order");
        }
        if (inserted == 0) {
            return repeated(event, recorded(event));
        }
        if (!applied) {
            log.warn("Payment {} for order {} needs review: {}", event.gatewayReference(), event.orderId(), outcome);
        }
        return applied ? Result.APPLIED : Result.REVIEW;
    }

    private static Result repeated(PaymentEvent event, List<Charge> known) {
        if (known.stream().allMatch(charge -> charge.matches(event))) {
            return Result.DUPLICATE;
        }
        log.error("The gateway contradicts itself: {} but we had recorded {}", event, known);
        return Result.CONFLICT;
    }

    private List<Charge> recorded(PaymentEvent event) {
        return jdbc.sql("""
                        select gateway_reference, order_id, amount from payments
                        where event_id = :eventId or gateway_reference = :reference""")
                .param("eventId", event.eventId())
                .param("reference", event.gatewayReference())
                .query(Charge.class)
                .list();
    }
}
