package com.cezar.orders.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.cezar.orders.support.IntegrationTest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

// The relay takes every pending event in the database, so these tests clear the outbox. That is safe because JUnit
// runs one test at a time here; turning on parallel tests would need @Isolated on this class.
class OutboxTest extends IntegrationTest {

    @Autowired
    Outbox outbox;
    @Autowired
    OutboxRelay relay;
    @Autowired
    TransactionTemplate transaction;
    @Autowired
    PlatformTransactionManager transactions;

    private final List<String> sent = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    @AfterEach
    void startEmpty() {
        jdbc.sql("delete from outbox where published_at is null").update();
    }

    /** A relay whose broker refuses the events matching the predicate. */
    @SuppressWarnings("unchecked")
    private OutboxRelay relayRefusing(Predicate<String> refuse) {
        KafkaTemplate<String, String> broker = mock(KafkaTemplate.class);
        when(broker.send(any(String.class), any(String.class), any(String.class))).thenAnswer(call -> {
            String payload = call.getArgument(2);
            if (refuse.test(payload)) {
                return CompletableFuture.failedFuture(new KafkaException("refused"));
            }
            sent.add(payload);
            return CompletableFuture.completedFuture(null);
        });
        return new OutboxRelay(jdbc, broker, transactions,
                new OutboxProperties("test", Duration.ofDays(7)), new SimpleMeterRegistry());
    }

    private void append(UUID aggregate, String marker) {
        transaction.executeWithoutResult(s -> outbox.append("Test", aggregate, Map.of("marker", marker)));
    }

    private int pending() {
        return jdbc.sql("select count(*) from outbox where published_at is null").query(Integer.class).single();
    }

    @Test
    void an_event_dies_with_its_transaction() {
        UUID aggregate = UUID.randomUUID();
        transaction.executeWithoutResult(status -> {
            outbox.append("Test", aggregate, Map.of());
            status.setRollbackOnly();
        });
        assertThat(count("outbox where aggregate_id = :p", aggregate)).isZero();
    }

    @Test
    void appending_outside_a_transaction_is_a_bug_and_fails_loudly() {
        assertThatThrownBy(() -> outbox.append("Test", UUID.randomUUID(), Map.of())).isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void events_wait_out_a_broker_outage() {
        append(UUID.randomUUID(), "a");
        append(UUID.randomUUID(), "b");

        relayRefusing(p -> true).drain();
        assertThat(pending()).isEqualTo(2);
        assertThat(sent).isEmpty();

        skipTheWait();
        relayRefusing(p -> false).drain();
        assertThat(pending()).isZero();
        assertThat(sent).hasSize(2);
    }

    @Test
    void a_later_event_never_overtakes_an_earlier_one_and_other_orders_are_not_held_up() {
        UUID stuck = UUID.randomUUID();
        append(stuck, "stuck-1");
        append(stuck, "stuck-2");
        append(UUID.randomUUID(), "other");

        relayRefusing(p -> p.contains("stuck-1")).drain();
        assertThat(sent).singleElement().asString().contains("other");

        skipTheWait();
        relayRefusing(p -> false).drain();
        assertThat(sent).hasSize(3);
        assertThat(sent.get(1)).contains("stuck-1");
        assertThat(sent.get(2)).contains("stuck-2");
    }

    @Test
    void an_event_stamped_with_a_later_time_than_the_next_one_still_goes_first() {
        UUID order = UUID.randomUUID();
        append(order, "first");
        append(order, "second");
        // What a transaction that began later, but wrote first, leaves behind: next_attempt_at is now(), its start time
        jdbc.sql("update outbox set next_attempt_at = now() + interval '1 minute' where id = (select min(id) from outbox where aggregate_id = :a)")
                .param("a", order).update();

        relayRefusing(p -> false).drain();
        assertThat(sent).hasSize(2);
        assertThat(sent.get(0)).contains("first");
    }

    @Test
    void a_hundred_events_that_keep_failing_do_not_starve_the_next_one() {
        for (int i = 0; i < 100; i++) { // a full batch
            append(UUID.randomUUID(), "broken");
        }
        append(UUID.randomUUID(), "healthy");

        OutboxRelay relay = relayRefusing(p -> p.contains("broken"));
        relay.drain();
        relay.drain();

        assertThat(sent).singleElement().asString().contains("healthy");
    }

    /** The real Kafka client refuses this one on the spot, instead of failing later like a network error. */
    @Test
    void an_event_too_big_for_kafka_does_not_block_the_queue() {
        append(UUID.randomUUID(), "x".repeat(2_000_000));
        append(UUID.randomUUID(), "healthy");

        relay.drain();

        assertThat(pending()).isEqualTo(1);
    }

    /**
     * An event that can never be sent holds back its order's later events and keeps the lag alert firing, so a real
     * outage later would raise nothing new. Parked by hand (docs/cases.md), it lets both go on, and stays in sight.
     */
    @Test
    void a_parked_event_lets_its_order_go_on_and_clears_the_lag() {
        UUID order = UUID.randomUUID();
        append(order, "poison");
        append(order, "after");
        OutboxRelay relay = relayRefusing(p -> p.contains("poison"));
        relay.drain();
        assertThat(sent).isEmpty(); // "after" waits behind "poison"
        assertThat(relay.lagSeconds()).isPositive();
        assertThat(relay.parkedEvents()).isZero();

        // Parked, and its pause over: parked must keep it out even when it would be due again
        jdbc.sql("update outbox set parked_at = now(), next_attempt_at = now() where payload like '%poison%' and published_at is null").update();
        relay.drain();
        assertThat(sent).singleElement().asString().contains("after");
        assertThat(relay.lagSeconds()).isZero();
        assertThat(relay.parkedEvents()).isEqualTo(1);

        // Fixed: sent again, as the runbook says
        jdbc.sql("update outbox set parked_at = null, attempts = 0, next_attempt_at = now() where payload like '%poison%' and published_at is null").update();
        relayRefusing(p -> false).drain();
        assertThat(sent).hasSize(2);
        assertThat(relay.parkedEvents()).isZero();
    }

    /** Doubling the pause for ever would overflow the database's arithmetic after a long outage. */
    @Test
    void an_event_can_fail_thousands_of_times_and_still_recover() {
        append(UUID.randomUUID(), "unlucky");
        jdbc.sql("update outbox set attempts = 5000 where published_at is null").update();

        relayRefusing(p -> true).drain();
        assertThat(count("outbox where published_at is null and attempts = :p and next_attempt_at < now() + interval '1 minute'", 5001)).isEqualTo(1);

        skipTheWait();
        relayRefusing(p -> false).drain();
        assertThat(sent).hasSize(1);
    }

    @Test
    void the_pause_starts_when_the_attempt_ends() {
        append(UUID.randomUUID(), "slow");
        relayRefusing(p -> {
            pause(1500); // longer than the first pause
            return true;
        }).drain();

        assertThat(count("outbox where published_at is null and next_attempt_at > clock_timestamp() and attempts = :p", 1)).isEqualTo(1);
    }

    @Test
    void without_a_broker_only_one_event_pays_for_the_timeout() {
        for (int i = 0; i < 10; i++) {
            append(UUID.randomUUID(), "e" + i);
        }
        var calls = new AtomicInteger();
        relayRefusing(p -> {
            calls.incrementAndGet();
            throw new KafkaException("Send failed", new org.apache.kafka.common.errors.TimeoutException("no broker"));
        }).drain();

        assertThat(calls).hasValue(1);
        assertThat(pending()).isEqualTo(10);
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private void skipTheWait() {
        jdbc.sql("update outbox set next_attempt_at = now()").update();
    }

    @Test
    void two_instances_do_not_publish_the_same_event() throws Exception {
        for (int i = 0; i < 50; i++) {
            append(UUID.randomUUID(), "e" + i);
        }
        OutboxRelay one = relayRefusing(p -> false);
        Callable<Void> drain = () -> {
            one.drain();
            return null;
        };
        race(Collections.nCopies(4, drain));
        one.drain();

        assertThat(sent).hasSize(50).doesNotHaveDuplicates();
    }

    @Test
    void purging_keeps_recent_and_unpublished_events() {
        UUID old = UUID.randomUUID();
        append(old, "old");
        UUID recent = UUID.randomUUID();
        append(recent, "recent");
        relayRefusing(p -> false).drain();
        jdbc.sql("update outbox set published_at = now() - interval '8 days' where aggregate_id = :id").param("id", old).update();
        UUID unpublished = UUID.randomUUID();
        append(unpublished, "unpublished");

        relay.purge();

        assertThat(count("outbox where aggregate_id = :p", old)).isZero();
        assertThat(count("outbox where aggregate_id = :p", recent)).isEqualTo(1);
        assertThat(count("outbox where aggregate_id = :p", unpublished)).isEqualTo(1);
    }
}
