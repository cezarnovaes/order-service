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
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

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
    void startEmpty() {
        relay.drain();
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

        relayRefusing(p -> false).drain();
        assertThat(sent).hasSize(3);
        assertThat(sent.get(1)).contains("stuck-1");
        assertThat(sent.get(2)).contains("stuck-2");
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
        append(UUID.randomUUID(), "recent");
        relayRefusing(p -> false).drain();
        jdbc.sql("update outbox set published_at = now() - interval '8 days' where aggregate_id = :id").param("id", old).update();
        UUID unpublished = UUID.randomUUID();
        append(unpublished, "unpublished");

        relay.purge();

        assertThat(count("outbox where aggregate_id = :p", old)).isZero();
        assertThat(count("outbox where aggregate_id = :p", unpublished)).isEqualTo(1);
    }
}
