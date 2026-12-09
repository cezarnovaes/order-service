package com.cezar.orders.messaging;

import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

@Configuration
class KafkaConfig {

    private static final int PARTITIONS = 3;

    @Bean
    NewTopic ordersTopic(@Value("${app.outbox.topic}") String topic) {
        return TopicBuilder.name(topic).partitions(PARTITIONS).replicas(1).build();
    }

    @Bean
    NewTopic ordersDeadLetterTopic(@Value("${app.outbox.topic}") String topic) {
        return TopicBuilder.name(topic + "-dlt").partitions(PARTITIONS).replicas(1).build();
    }

    /**
     * A message that can never succeed goes straight to the dead-letter topic. Anything else is taken as
     * an outage on our side (database down) and retried without limit: giving up would lose sales.
     */
    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafka, MeterRegistry metrics) {
        var backOff = new ExponentialBackOff(500, 2);
        backOff.setMaxInterval(10_000);
        var deadLetters = new DeadLetterPublishingRecoverer(kafka);
        var handler = new DefaultErrorHandler((message, error) -> {
            metrics.counter("events.dead").increment(); // alert on this: the report is missing a sale
            deadLetters.accept(message, error);
        }, backOff);
        handler.addNotRetryableExceptions(MalformedEventException.class, DataIntegrityViolationException.class);
        return handler;
    }
}
