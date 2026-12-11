package com.cezar.orders.messaging;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.util.backoff.ExponentialBackOff;

@Configuration
class KafkaConfig {

    /**
     * Set here rather than left to the broker, because the consumer forgets the events it handled after 30 days
     * (SalesProjection#forgetOldEvents). A message kept longer could be read again after an offset reset and be
     * counted twice.
     */
    public static final Duration RETENTION = Duration.ofDays(7);

    /**
     * As long as the consumer remembers events (30 days), so that a dead letter replayed twice
     * (scripts/replay-dead-letters.sh) is still recognised the second time.
     */
    public static final Duration DEAD_LETTER_RETENTION = Duration.ofDays(30);

    /**
     * One copy is right for the single broker of the demo. On a real cluster set app.kafka.replicas to 3: with one copy,
     * a lost disk loses events the outbox has already marked as published. The dead-letter topic has as many partitions
     * as the main one, because a failed record goes to the partition of the same number.
     */
    @Bean
    NewTopic ordersTopic(@Value("${app.outbox.topic}") String topic, @Value("${app.kafka.partitions}") int partitions,
                         @Value("${app.kafka.replicas}") short replicas) {
        return TopicBuilder.name(topic).partitions(partitions).replicas(replicas)
                .config(TopicConfig.RETENTION_MS_CONFIG, String.valueOf(RETENTION.toMillis()))
                .build();
    }

    @Bean
    NewTopic ordersDeadLetterTopic(@Value("${app.outbox.topic}") String topic, @Value("${app.kafka.partitions}") int partitions,
                                   @Value("${app.kafka.replicas}") short replicas) {
        return TopicBuilder.name(topic + "-dlt").partitions(partitions).replicas(replicas)
                .config(TopicConfig.RETENTION_MS_CONFIG, String.valueOf(DEAD_LETTER_RETENTION.toMillis()))
                .build();
    }

    /**
     * Any database error is retried, without limit, except one about the data itself (a constraint, a value that cannot
     * be stored): down, busy, locked, but also a table missing during a deploy or a permission lost. Those are about our
     * side, not the message, and giving up would lose sales. A message that cannot be read, a value the database
     * rejects, or an error nobody foresaw goes to the dead-letter topic, where an alert sees it: retrying a bug for ever
     * would stop a third of the sales from being counted, behind one message. Once fixed, scripts/replay-dead-letters.sh
     * sends them through again; the consumer drops any it had already counted.
     */
    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafka, MeterRegistry metrics) {
        var backOff = new ExponentialBackOff(500, 2);
        backOff.setMaxInterval(10_000);
        var deadLetters = new DeadLetterPublishingRecoverer(kafka);
        Counter dead = metrics.counter("events.dead"); // an alert watches it: the report is missing a sale
        var handler = new DefaultErrorHandler((message, error) -> {
            deadLetters.accept(message, error);
            dead.increment(); // afterwards, because if Kafka refuses it this runs again
        }, backOff);
        handler.defaultFalse(true);
        handler.addRetryableExceptions(DataAccessException.class, CannotCreateTransactionException.class);
        handler.addNotRetryableExceptions(DataIntegrityViolationException.class);
        return handler;
    }
}
