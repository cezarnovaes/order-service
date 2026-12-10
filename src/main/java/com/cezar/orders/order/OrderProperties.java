package com.cezar.orders.order;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param paymentWindow how long the customer has to pay
 * @param latePaymentGrace how long after the deadline a payment made in time may still arrive, when our side was down
 *                         or the gateway slow; the order keeps its stock until then
 * @param maxUnpaid how many unpaid orders one customer may have, 0 for no limit
 */
@ConfigurationProperties("app.order")
record OrderProperties(Duration paymentWindow, Duration latePaymentGrace, int maxUnpaid) {
}
