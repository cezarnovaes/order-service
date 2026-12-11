package com.cezar.orders.outbox;

import com.cezar.orders.shared.BatchedDelete;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.common.errors.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Moves events from the outbox table to Kafka, at least once and in order per aggregate.
 *
 * <ul>
 *   <li>An advisory lock elects one active relay, so more instances mean failover, not reordering.</li>
 *   <li>A batch holds at most one event per aggregate (its oldest). Every event in it can therefore be
 *       sent in parallel and fail on its own, and a later event still never overtakes an earlier one.</li>
 *   <li>A failed event steps aside for a while, so events that keep failing cannot fill every batch. It is never
 *       given up: that would lose a sale, so it stays in the lag metric, whose alert is in monitoring/alerts.yml, until somebody looks.
 *       One that can never succeed is parked by hand (parked_at, runbook in docs/cases.md): its order goes on without it,
 *       the lag alert clears, and a gauge of its own keeps it in sight until it is sent again or dropped.</li>
 *   <li>Crashing between the Kafka ack and the commit resends the event; consumers drop duplicates. The order holds
 *       up to those duplicates: if a relay loses the lock with a send still in flight, its copy of an event can land
 *       after the next relay has sent that event and the following ones.</li>
 * </ul>
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final int BATCH_SIZE = 100;
    private static final long LOCK_ID = 7_301_001;
    /**
     * Counted from the end of the send loop, when every send() has returned (each may first block up to max.block.ms
     * waiting for metadata). The producer's delivery.timeout.ms (8 s) runs from that return, so it always settles first.
     */
    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(10);

    private record Pending(long id, UUID aggregateId, String payload) {
    }

    private final JdbcClient jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate transaction;
    private final OutboxProperties properties;

    OutboxRelay(JdbcClient jdbc, KafkaTemplate<String, String> kafka, PlatformTransactionManager transactions,
                OutboxProperties properties, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.transaction = new TransactionTemplate(transactions);
        this.properties = properties;
        Gauge.builder("outbox.oldest.unpublished.seconds", this, OutboxRelay::lagSeconds)
                .description("Age of the oldest event not yet in Kafka, parked ones aside. Alert on this.")
                .register(metrics);
        Gauge.builder("outbox.parked", this, OutboxRelay::parkedEvents)
                .description("Events set aside by hand, which the report is missing until they are sent again")
                .register(metrics);
    }

    /** Publishes until nothing is left, or until a batch makes no progress (broker down, or not the active relay). */
    @Scheduled(fixedDelayString = "${app.outbox.poll-interval}")
    public void drain() {
        Integer published;
        do {
            published = transaction.execute(status -> publishBatch());
        } while (published != null && published > 0);
    }

    @Scheduled(cron = "0 15 3 * * *")
    void purge() {
        BatchedDelete.olderThan(jdbc, "outbox", "published_at", properties.retention());
    }

    private int publishBatch() {
        boolean active = jdbc.sql("select pg_try_advisory_xact_lock(:id)").param("id", LOCK_ID).query(Boolean.class).single();
        if (!active) {
            return 0;
        }
        Set<UUID> aggregates = new HashSet<>();
        List<Pending> batch = oldestEvents().stream().filter(event -> aggregates.add(event.aggregateId())).toList();
        List<Long> published = new ArrayList<>();
        List<Long> failed = new ArrayList<>();
        Map<Long, CompletableFuture<?>> inFlight = send(batch);
        Instant deadline = Instant.now().plus(SEND_TIMEOUT); // after the loop: see SEND_TIMEOUT
        inFlight.forEach((id, future) -> (arrived(id, future, deadline) ? published : failed).add(id));
        if (!published.isEmpty()) {
            jdbc.sql("update outbox set published_at = now() where id in (:ids)").param("ids", published).update();
        }
        if (!failed.isEmpty()) {
            // clock_timestamp(), because now() is when this transaction started, and a timeout takes longer than the pause
            jdbc.sql("""
                            update outbox set attempts = attempts + 1,
                                next_attempt_at = clock_timestamp() + power(2, least(attempts, 5)) * interval '1 second'
                            where id in (:ids)""")
                    .param("ids", failed)
                    .update();
        }
        return published.size();
    }

    /**
     * A new event (attempts = 0) is always due. Its next_attempt_at is now() of the transaction that wrote it, which is
     * when that transaction began, not when it committed: an earlier event can carry a later time than the next one,
     * and a filter on that time alone would publish the second first.
     * <p>
     * Kept free of per-row subqueries on purpose. This table is nearly always empty, so PostgreSQL plans for no rows;
     * asking for "the oldest of each order" in SQL made it compare every event with every other under sudden load.
     */
    private List<Pending> oldestEvents() {
        return jdbc.sql("""
                        select id, aggregate_id, payload from outbox
                        where published_at is null and parked_at is null and (attempts = 0 or next_attempt_at <= now())
                          and aggregate_id not in (select aggregate_id from outbox
                                                   where published_at is null and parked_at is null
                                                     and attempts > 0 and next_attempt_at > now())
                        order by id limit :size""")
                .param("size", BATCH_SIZE)
                .query(Pending.class)
                .list();
    }

    private Map<Long, CompletableFuture<?>> send(List<Pending> batch) {
        Map<Long, CompletableFuture<?>> inFlight = new LinkedHashMap<>();
        for (Pending event : batch) {
            try {
                inFlight.put(event.id(), kafka.send(properties.topic(), event.aggregateId().toString(), event.payload()));
            } catch (RuntimeException e) {
                inFlight.put(event.id(), CompletableFuture.failedFuture(e));
                if (NestedExceptionUtils.getMostSpecificCause(e) instanceof TimeoutException) {
                    break; // no broker: send() itself blocks, so do not pay that for the whole batch
                }
            }
        }
        return inFlight;
    }

    private static boolean arrived(Long id, CompletableFuture<?> future, Instant deadline) {
        try {
            future.get(Math.max(0, Duration.between(Instant.now(), deadline).toMillis()), TimeUnit.MILLISECONDS);
            return true;
        } catch (InterruptedException e) {
            // Shutting down. Roll the batch back; whatever Kafka already has is sent again and dropped as a duplicate
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing", e);
        } catch (Exception e) {
            log.warn("Outbox event {} not published, will retry: {}", id, e.toString());
            return false;
        }
    }

    double parkedEvents() {
        return jdbc.sql("select count(*) from outbox where published_at is null and parked_at is not null")
                .query(Double.class).single();
    }

    double lagSeconds() {
        return jdbc.sql("""
                        select extract(epoch from now() - created_at) from outbox
                        where published_at is null and parked_at is null order by id limit 1""")
                .query(Double.class)
                .optional()
                .orElse(0.0);
    }
}
