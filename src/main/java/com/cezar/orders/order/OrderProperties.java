package com.cezar.orders.order;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** @param paymentWindow how long an unpaid order may hold its stock */
@ConfigurationProperties("app.order")
record OrderProperties(Duration paymentWindow) {
}
