package com.cezar.orders.order;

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

    OrderExpiryJob(OrderLifecycle lifecycle, JdbcClient jdbc) {
        this.lifecycle = lifecycle;
        this.jdbc = jdbc;
    }

    @Scheduled(fixedDelayString = "${app.order.expiry-interval}")
    public void run() {
        int expired = 0;
        while (lifecycle.expireNext()) {
            expired++;
        }
        if (expired > 0) {
            log.info("Cancelled {} unpaid order(s) and returned their stock", expired);
        }
    }

    /** No client retries a checkout a month later. */
    @Scheduled(cron = "0 45 3 * * *")
    void forgetOldKeys() {
        jdbc.sql("delete from order_requests where created_at < now() - interval '30 days'").update();
    }
}
