package com.cezar.orders.shared;

import static org.assertj.core.api.Assertions.assertThat;

import com.cezar.orders.support.IntegrationTest;
import org.junit.jupiter.api.Test;

/** Both limits are set per connection by the pool (application.yml), and two statements in one setting are easy to break. */
class DatabaseSettingsTest extends IntegrationTest {

    @Test
    void every_connection_gives_up_on_a_stuck_lock_or_a_runaway_query() {
        assertThat(jdbc.sql("show lock_timeout").query(String.class).single()).isEqualTo("5s");
        assertThat(jdbc.sql("show statement_timeout").query(String.class).single()).isEqualTo("30s");
    }
}
