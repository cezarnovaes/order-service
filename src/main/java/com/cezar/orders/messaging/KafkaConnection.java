package com.cezar.orders.messaging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.Lifecycle;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Creates the topics and starts the consumers once Kafka answers. Spring would do both while starting up,
 * and only then: with no broker at that moment the application would not start, or would start without topics.
 * Once connected, the Kafka client reconnects by itself. Topics deleted after that come back when the application restarts.
 */
@Component
public class KafkaConnection {

    private static final Logger log = LoggerFactory.getLogger(KafkaConnection.class);

    private final KafkaAdmin admin;
    private final KafkaListenerEndpointRegistry consumers;

    private volatile boolean connected;

    KafkaConnection(KafkaAdmin admin, KafkaListenerEndpointRegistry consumers) {
        this.admin = admin;
        this.consumers = consumers;
    }

    @Scheduled(fixedDelayString = "${app.kafka-check-interval}")
    public void ensure() {
        if (connected) {
            return;
        }
        try {
            connected = admin.initialize();
            if (connected) {
                consumers.getListenerContainers().forEach(Lifecycle::start);
            }
        } catch (RuntimeException e) {
            connected = false;
            log.warn("Kafka is not available yet: {}", e.toString());
        }
    }
}
