package com.cezar.orders.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cezar.orders.support.IntegrationTest;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;

/**
 * The migrations as the application runs them (same Flyway settings), each test on a database of its own, so that
 * failures and locks can be staged without touching the shared one.
 */
class MigrationTest extends IntegrationTest {

    @Autowired
    Flyway configured;
    @Autowired
    HikariDataSource pool;

    private String url;

    private Flyway flyway(String target) {
        return Flyway.configure().configuration(configured.getConfiguration())
                .dataSource(url, pool.getUsername(), pool.getPassword())
                .target(target)
                .load();
    }

    private void newDatabase() {
        String name = "migration_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.sql("create database " + name).update();
        url = pool.getJdbcUrl().replaceFirst("/[^/?]+\\?", "/" + name + "?");
    }

    private Connection connect() throws Exception {
        return DriverManager.getConnection(url, pool.getUsername(), pool.getPassword());
    }

    /** The newest migration, read from the shared database (fully migrated), so a new migration needs no edit here. */
    private int newest() {
        return jdbc.sql("select max(version::int) from flyway_schema_history").query(Integer.class).single();
    }

    private String one(String sql) throws Exception {
        try (var c = connect(); var rs = c.createStatement().executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    @Test
    void migrations_give_up_on_a_lock_unless_they_are_built_to_wait() {
        assertThat(configured.getConfiguration().getInitSql()).isEqualTo("SET lock_timeout = '10s'");
        assertThat(configured.getConfiguration().getPlaceholders()).containsEntry("migration_lock_timeout", "10s");
    }

    /**
     * The pool's connections stop any statement after 30 seconds; building an index on a big table takes longer. The
     * tests' container hands Flyway connections of its own whatever the settings say, so this starts application.yml
     * the way production does, with the database given by properties.
     */
    @Test
    void migrations_do_not_run_on_the_pool_and_its_statement_timeout() {
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class))
                .withPropertyValues("spring.datasource.url=" + pool.getJdbcUrl(),
                        "spring.datasource.username=" + pool.getUsername(), "spring.datasource.password=" + pool.getPassword())
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    try (var c = context.getBean(Flyway.class).getConfiguration().getDataSource().getConnection();
                            var rs = c.createStatement().executeQuery("show statement_timeout")) {
                        rs.next();
                        assertThat(rs.getString(1)).isEqualTo("0");
                    }
                });
        assertThat(jdbc.sql("show statement_timeout").query(String.class).single()).isEqualTo("30s"); // the pool's
    }

    /** Killed by a health check after building the index but before Flyway wrote it down: the next start must work. */
    @Test
    void a_migration_cut_short_runs_again_on_the_next_start() throws Exception {
        newDatabase();
        flyway("4").migrate();
        try (var c = connect()) {
            c.createStatement().execute("create index order_requests_created_idx on order_requests (created_at)");
        }

        flyway("latest").migrate();

        assertThat(one("select string_agg(version || ':' || success, ',' order by installed_rank) from flyway_schema_history"))
                .isEqualTo(IntStream.rangeClosed(1, newest()).mapToObj(v -> v + ":true").collect(Collectors.joining(",")));
        assertThat(one("select am.amname || ' ' || i.indisvalid from pg_index i join pg_class c on c.oid = i.indexrelid "
                + "join pg_am am on am.oid = c.relam where c.relname = 'order_requests_created_idx'")).isEqualTo("btree true");
    }

    /** A statement that failed leaves a failed record; once the cause is gone, one start with repair-first fixes it. */
    @Test
    void a_failed_migration_needs_one_start_with_repair_first() throws Exception {
        newDatabase();
        flyway("5").migrate();
        try (var c = connect()) {
            c.createStatement().execute("create table processed_events_processed_idx (x int)"); // the name V6 needs
        }
        assertThatThrownBy(() -> flyway("latest").migrate()).isInstanceOf(FlywayException.class);
        try (var c = connect()) {
            c.createStatement().execute("drop table processed_events_processed_idx");
        }

        FlywayMigrationStrategy plain = new MigrationConfig().migrationStrategy(false);
        assertThatThrownBy(() -> plain.migrate(flyway("latest"))).isInstanceOf(FlywayException.class);
        new MigrationConfig().migrationStrategy(true).migrate(flyway("latest"));

        assertThat(one("select count(*) filter (where not success) || '/' || max(version::int) from flyway_schema_history"))
                .isEqualTo("0/" + newest());
    }

    /**
     * An ALTER TABLE behind a long transaction fails after the lock timeout instead of queueing every request on that
     * table behind it; CREATE INDEX CONCURRENTLY, which has to wait for old transactions, waits as long as it takes.
     */
    @Test
    void a_blocking_change_gives_up_but_an_index_built_concurrently_waits() throws Exception {
        newDatabase();
        flyway("4").migrate();

        long started = System.nanoTime();
        try (var reader = connect()) {
            reader.setAutoCommit(false);
            reader.createStatement().execute("lock table order_requests in row exclusive mode"); // as any open write does
            var release = CompletableFuture.runAsync(() -> sleep(Duration.ofSeconds(12)))
                    .thenRun(() -> rollback(reader));
            flyway("7").migrate(); // V5 waits for that transaction, longer than the 10 s lock timeout
            release.join();
        }
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThan(Duration.ofSeconds(12));

        try (var reader = connect()) {
            reader.setAutoCommit(false);
            reader.createStatement().execute("select count(*) from payments");
            var altering = CompletableFuture.runAsync(() -> flyway("8").migrate());
            try {
                // Without the timeout it would wait for ever: give up on it after 30 s and fail, rather than hang
                assertThatThrownBy(() -> altering.get(30, java.util.concurrent.TimeUnit.SECONDS))
                        .hasStackTraceContaining("lock timeout");
            } finally {
                reader.rollback(); // lets a migration that was waiting finish, whatever happened above
                altering.handle((done, failure) -> null).join();
            }
        }
        flyway("8").migrate(); // V8 runs in a transaction: its failure left nothing behind
        assertThat(one("select max(version::int) from flyway_schema_history where success")).isEqualTo("8");
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void rollback(Connection connection) {
        try {
            connection.rollback();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
