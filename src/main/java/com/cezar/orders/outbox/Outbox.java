package com.cezar.orders.outbox;

import com.cezar.orders.shared.UuidV7;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Stores an event in the same transaction as the change it announces, so either both happen or neither
 * does. {@link OutboxRelay} takes it to Kafka afterwards.
 */
@Component
public class Outbox {

    record Envelope(UUID eventId, String type, UUID aggregateId, Instant occurredAt, Object data) {
    }

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Clock clock;

    Outbox(JdbcClient jdbc, JsonMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void append(String type, UUID aggregateId, Object data) {
        Instant now = clock.instant();
        UUID eventId = UuidV7.at(now);
        jdbc.sql("insert into outbox (event_id, aggregate_id, type, payload) values (:eventId, :aggregateId, :type, :payload)")
                .param("eventId", eventId)
                .param("aggregateId", aggregateId)
                .param("type", type)
                .param("payload", json.writeValueAsString(new Envelope(eventId, type, aggregateId, now, data)))
                .update();
    }
}
