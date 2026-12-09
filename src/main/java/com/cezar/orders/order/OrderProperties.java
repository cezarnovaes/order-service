package com.cezar.orders.order;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param paymentWindow how long an unpaid order may hold its stock
 * @param maxUnpaid how many unpaid orders one customer may have, 0 for no limit
 */
@ConfigurationProperties("app.order")
record OrderProperties(Duration paymentWindow, int maxUnpaid) {
}
