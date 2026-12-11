package com.cezar.orders.shared;

import static org.assertj.core.api.Assertions.assertThat;

import com.cezar.orders.support.IntegrationTest;
import org.junit.jupiter.api.Test;

/** Settings and indexes that nothing else would notice were gone until the database grew. */
class DatabaseSettingsTest extends IntegrationTest {

    /** Both limits are set per connection by the pool (application.yml), and two statements in one setting are easy to break. */
    @Test
    void every_connection_gives_up_on_a_stuck_lock_or_a_runaway_query() {
        assertThat(jdbc.sql("show lock_timeout").query(String.class).single()).isEqualTo("5s");
        assertThat(jdbc.sql("show statement_timeout").query(String.class).single()).isEqualTo("30s");
    }

    /** BRIN stops helping once the cleanups make room at the front of the table (docs/decisions.md). */
    @Test
    void the_nightly_cleanups_find_old_rows_through_a_valid_btree() {
        var indexes = jdbc.sql("""
                        select c.relname || ' ' || am.amname || ' ' || i.indisvalid from pg_index i
                        join pg_class c on c.oid = i.indexrelid join pg_am am on am.oid = c.relam
                        where i.indrelid in ('order_requests'::regclass, 'processed_events'::regclass)
                          and pg_get_indexdef(i.indexrelid) ~ '\\((created_at|processed_at)\\)'""")
                .query(String.class).list();
        assertThat(indexes).containsExactlyInAnyOrder(
                "order_requests_created_idx btree true", "processed_events_processed_idx btree true");
    }
}
