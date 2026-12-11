package com.cezar.orders.shared;

import java.time.Duration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The nightly cleanups. One DELETE of a whole backlog can outlast the 30-second statement timeout: it would then fail
 * every night while the backlog grows, until it never succeeds. Slices of a few thousand rows each commit on their own,
 * and SKIP LOCKED lets every instance running the same cron share the work instead of queueing on each other's rows.
 */
public final class BatchedDelete {

    private static final int BATCH = 5_000;

    private BatchedDelete() {
    }

    /**
     * Not inside a transaction: each slice commits, so its locks go as soon as it is done.
     *
     * @param table  and column are the caller's constants, never input
     * @return how many rows this instance deleted
     */
    public static int olderThan(JdbcClient jdbc, String table, String column, Duration age) {
        return olderThan(jdbc, table, column, age, BATCH);
    }

    static int olderThan(JdbcClient jdbc, String table, String column, Duration age, int batch) {
        String slice = """
                delete from %1$s where ctid = any(array(
                    select ctid from %1$s where %2$s < now() - make_interval(secs => :seconds)
                    limit :batch for update skip locked))""".formatted(table, column);
        int total = 0;
        int deleted;
        do {
            deleted = jdbc.sql(slice).param("seconds", (double) age.toSeconds()).param("batch", batch).update();
            total += deleted;
        } while (deleted == batch);
        return total;
    }
}
