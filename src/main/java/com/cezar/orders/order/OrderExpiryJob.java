package com.cezar.orders.order;

import com.cezar.orders.shared.BatchedDelete;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Unpaid orders hold stock nobody else can buy; this gives it back. One transaction per order keeps locks short. */
@Component
public class OrderExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(OrderExpiryJob.class);

    private final OrderLifecycle lifecycle;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final Duration grace;

    OrderExpiryJob(OrderLifecycle lifecycle, JdbcClient jdbc, Clock clock, MeterRegistry metrics, OrderProperties properties) {
        this.lifecycle = lifecycle;
        this.jdbc = jdbc;
        this.clock = clock;
        this.grace = properties.latePaymentGrace();
        Gauge.builder("orders.overdue.oldest.seconds", this, OrderExpiryJob::oldestOverdueSeconds)
                .description("How long the oldest unpaid order has been due for cancellation (deadline plus grace). The job runs every 30 s; alert on minutes.")
                .register(metrics);
    }

    @Scheduled(fixedDelayString = "${app.order.expiry-interval}")
    public void run() {
        int expired = 0;
        Set<UUID> failed = new HashSet<>();
        while (true) {
            try {
                if (!lifecycle.expireNext(failed)) {
                    break;
                }
                expired++;
            } catch (OrderLifecycle.ExpiryFailure e) {
                // Skipped for the rest of this run, tried again in the next; the gauge shows it is stuck
                failed.add(e.orderId());
                log.error("Could not expire order {}; the other orders go on", e.orderId(), e.getCause());
            }
        }
        if (expired > 0) {
            log.info("Cancelled {} unpaid order(s) and returned their stock", expired);
        }
    }

    /** Served by orders_unpaid_idx: the oldest deadline is the first entry of the index. */
    double oldestOverdueSeconds() {
        return jdbc.sql("""
                        select coalesce(extract(epoch from :cutoff - min(expires_at)), 0) from orders
                        where status = 'PENDING_PAYMENT' and expires_at <= :cutoff""")
                .param("cutoff", Timestamp.from(clock.instant().minus(grace)))
                .query(Double.class)
                .single();
    }

    /** No client retries a checkout a month later. */
    @Scheduled(cron = "0 45 3 * * *")
    void forgetOldKeys() {
        BatchedDelete.olderThan(jdbc, "order_requests", "created_at", Duration.ofDays(30));
    }
}
