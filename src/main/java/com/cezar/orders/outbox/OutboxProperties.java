package com.cezar.orders.outbox;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.outbox")
record OutboxProperties(String topic, Duration retention) {
}
