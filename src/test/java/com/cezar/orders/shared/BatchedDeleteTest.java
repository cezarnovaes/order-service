package com.cezar.orders.shared;

import static org.assertj.core.api.Assertions.assertThat;

import com.cezar.orders.support.IntegrationTest;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

class BatchedDeleteTest extends IntegrationTest {

    @Autowired
    TransactionTemplate transaction;

    private List<UUID> events(int count, String age) {
        return jdbc.sql("insert into processed_events (event_id, processed_at) select gen_random_uuid(), now() - cast(:age as interval) "
                        + "from generate_series(1, :count) returning event_id")
                .param("age", age).param("count", count).query(UUID.class).list();
    }

    private long left(List<UUID> ids) {
        return jdbc.sql("select count(*) from processed_events where event_id = any(:ids)")
                .param("ids", ids.toArray(UUID[]::new)).query(Long.class).single();
    }

    /** A backlog larger than one slice goes in several, and nothing younger than the limit is touched. */
    @Test
    void a_backlog_is_deleted_slice_by_slice_down_to_the_last_row() {
        List<UUID> old = events(25, "40 days");
        List<UUID> recent = events(3, "1 day");

        assertThat(BatchedDelete.olderThan(jdbc, "processed_events", "processed_at", Duration.ofDays(30), 10)).isGreaterThanOrEqualTo(25);

        assertThat(left(old)).isZero();
        assertThat(left(recent)).isEqualTo(3);
    }

    /** Two instances run the same cron: one steps around the rows the other holds instead of waiting for them. */
    @Test
    void an_instance_steps_around_rows_another_one_is_deleting() {
        List<UUID> old = events(5, "40 days");

        transaction.executeWithoutResult(status -> {
            jdbc.sql("select 1 from processed_events where event_id = :id for update").param("id", old.getFirst()).query(Integer.class).list();
            var other = CompletableFuture.supplyAsync(
                    () -> BatchedDelete.olderThan(jdbc, "processed_events", "processed_at", Duration.ofDays(30), 10));
            assertThat(other).succeedsWithin(Duration.ofSeconds(3)); // the pool's lock timeout is 5 s: no waiting at all
        });

        assertThat(left(old)).isEqualTo(1); // the held one is left for the next night
    }
}
