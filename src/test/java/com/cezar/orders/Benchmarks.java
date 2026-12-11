package com.cezar.orders;

import com.cezar.orders.support.Containers;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The measurements behind docs/benchmarks.md. The name keeps it out of the normal build; run it with
 * {@code ./mvnw test -Dtest=Benchmarks}. Plain JDBC, so the numbers are about the SQL and nothing else.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Benchmarks {

    private static final int RUNS = 5;

    private final PostgreSQLContainer postgres = new PostgreSQLContainer(Containers.postgresImage());
    private HikariDataSource pool;
    private JdbcTemplate jdbc;

    @BeforeAll
    void start() {
        postgres.start();
        var config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl() + "&reWriteBatchedInserts=true");
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        config.setMaximumPoolSize(20);
        pool = new HikariDataSource(config);
        // Same setting as spring.flyway.postgresql.transactional-lock in application.yml: with the default lock, Flyway holds
        // a transaction open and V4/V5 (CREATE INDEX CONCURRENTLY) wait for it forever
        Flyway.configure().dataSource(pool)
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load().migrate();
        jdbc = new JdbcTemplate(pool);
        jdbc.update("insert into accounts (email, password_hash, role) values ('bench@example.com', 'x', 'CUSTOMER')");
    }

    @AfterAll
    void stop() {
        pool.close();
        postgres.stop();
    }

    // ---- 1. Selling the last units -------------------------------------------------------------

    private interface Strategy {
        /** @return true if one unit was sold */
        boolean sell(Connection c, AtomicInteger retries) throws SQLException;
    }

    @Test
    void stock_strategies() throws Exception {
        jdbc.execute("create table bench_stock (id int primary key, stock int not null, version int not null)");
        jdbc.execute("create table bench_sales (id bigint generated always as identity primary key)");
        var strategies = new java.util.LinkedHashMap<String, Strategy>();
        strategies.put("read, check, write", Benchmarks::naive);
        strategies.put("optimistic + retry", Benchmarks::optimistic);
        strategies.put("SELECT FOR UPDATE", Benchmarks::pessimistic);
        strategies.put("conditional UPDATE", Benchmarks::conditional);

        System.out.println("\n| strategy | sold (stock was 500) | stock left | retries | total time | p95 per request |");
        System.out.println("|---|---|---|---|---|---|");
        for (var entry : strategies.entrySet()) {
            List<double[]> runs = new ArrayList<>();
            for (int run = 0; run <= RUNS; run++) {
                double[] result = flashSale(entry.getValue());
                if (run > 0) { // the first run only warms up
                    runs.add(result);
                }
            }
            runs.sort(java.util.Comparator.comparingDouble(r -> r[3]));
            double[] median = runs.get(RUNS / 2);
            System.out.printf("| %s | %.0f | %.0f | %.0f | %.0f ms | %.1f ms |%n",
                    entry.getKey(), median[0], median[1], median[2], median[3], median[4]);
        }
    }

    /** 1,000 buyers, 32 at a time, one unit each, 500 in stock. */
    private double[] flashSale(Strategy strategy) throws Exception {
        jdbc.execute("truncate bench_stock, bench_sales");
        jdbc.update("insert into bench_stock values (1, 500, 0)");
        var retries = new AtomicInteger();
        List<Double> latencies = new ArrayList<>();
        long start = System.nanoTime();
        try (var buyers = Executors.newFixedThreadPool(32)) {
            List<Future<Double>> futures = new ArrayList<>();
            for (int i = 0; i < 1000; i++) {
                futures.add(buyers.submit(() -> {
                    long t = System.nanoTime();
                    try (Connection c = pool.getConnection()) {
                        c.setAutoCommit(false);
                        if (strategy.sell(c, retries)) {
                            execute(c, "insert into bench_sales default values");
                        }
                        c.commit();
                    }
                    return (System.nanoTime() - t) / 1e6;
                }));
            }
            for (var f : futures) {
                latencies.add(f.get());
            }
        }
        double elapsed = (System.nanoTime() - start) / 1e6;
        latencies.sort(null);
        return new double[] {
                jdbc.queryForObject("select count(*) from bench_sales", Integer.class),
                jdbc.queryForObject("select stock from bench_stock", Integer.class),
                retries.get(), elapsed, latencies.get((int) (latencies.size() * 0.95))};
    }

    private static boolean naive(Connection c, AtomicInteger retries) throws SQLException {
        int stock = read(c, "select stock from bench_stock where id = 1")[0];
        return stock > 0 && execute(c, "update bench_stock set stock = " + (stock - 1) + " where id = 1") == 1;
    }

    private static boolean optimistic(Connection c, AtomicInteger retries) throws SQLException {
        while (true) {
            int[] row = read(c, "select stock, version from bench_stock where id = 1");
            if (row[0] == 0) {
                return false;
            }
            if (execute(c, "update bench_stock set stock = stock - 1, version = version + 1 where id = 1 and version = " + row[1]) == 1) {
                return true;
            }
            retries.incrementAndGet();
            c.rollback();
        }
    }

    private static boolean pessimistic(Connection c, AtomicInteger retries) throws SQLException {
        int stock = read(c, "select stock from bench_stock where id = 1 for update")[0];
        return stock > 0 && execute(c, "update bench_stock set stock = stock - 1 where id = 1") == 1;
    }

    private static boolean conditional(Connection c, AtomicInteger retries) throws SQLException {
        return execute(c, "update bench_stock set stock = stock - 1 where id = 1 and stock >= 1") == 1;
    }

    // ---- 2 and 3. A million orders -------------------------------------------------------------

    @Test
    void million_orders() {
        jdbc.update("insert into products (sku, name, price, stock) select 'P' || n, 'Product ' || n, 10 + n, 100 from generate_series(1, 200) n");
        jdbc.update("""
                insert into orders (id, customer_id, status, total, created_at, expires_at, paid_at)
                select gen_random_uuid(), 1, 'PAID', 100, t, t, t
                from (select now() - random() * interval '365 days' as t from generate_series(1, 1000000)) g""");
        jdbc.update("""
                insert into order_items (order_id, product_id, sku, name, unit_price, quantity)
                select o.id, 1 + (hashtext(o.id::text || k)::bigint & 2147483647) % 200, 'P', 'Product', 50, 1
                from orders o cross join generate_series(1, 2) k
                on conflict do nothing""");
        jdbc.update("""
                insert into daily_product_sales
                select (o.paid_at at time zone 'UTC')::date, i.product_id, sum(i.quantity), sum(i.quantity * i.unit_price)
                from orders o join order_items i on i.order_id = o.id group by 1, 2""");
        jdbc.execute("vacuum analyze");
        System.out.println("\norders: " + jdbc.queryForObject("select count(*) from orders", Long.class)
                + ", items: " + jdbc.queryForObject("select count(*) from order_items", Long.class)
                + ", projection rows: " + jdbc.queryForObject("select count(*) from daily_product_sales", Long.class));

        String live = """
                select i.product_id, p.sku, p.name, sum(i.quantity) as units, sum(i.quantity * i.unit_price) as revenue
                from orders o join order_items i on i.order_id = o.id join products p on p.id = i.product_id
                where o.status in ('PAID', 'SHIPPED') and o.paid_at >= now() - interval '%d days'
                group by i.product_id, p.sku, p.name order by revenue desc, i.product_id limit 10""";
        String projected = """
                select s.product_id, p.sku, p.name, sum(s.units) as units, sum(s.revenue) as revenue
                from daily_product_sales s join products p on p.id = s.product_id where s.day >= current_date - %d
                group by s.product_id, p.sku, p.name order by revenue desc, s.product_id limit 10""";
        for (int days : new int[] {30, 365}) {
            report("best sellers, " + days + " days, from the orders", live.formatted(days));
        }
        jdbc.execute("create index bench_paid_idx on orders (paid_at) include (id) where status in ('PAID', 'SHIPPED')");
        jdbc.execute("vacuum analyze orders");
        for (int days : new int[] {30, 365}) {
            report("same, plus an index on paid_at, " + days + " days", live.formatted(days));
            report("best sellers, " + days + " days, from the projection", projected.formatted(days));
        }

        for (int depth : new int[] {0, 10_000, 500_000, 990_000}) {
            String page = "select id, customer_id, status, total, created_at from orders order by created_at desc, id desc";
            report("OFFSET " + depth, page + " limit 20 offset " + depth);
            Map<String, Object> last = jdbc.queryForMap("select created_at, id from orders order by created_at desc, id desc limit 1 offset " + depth);
            report("keyset at " + depth, ("select id, customer_id, status, total, created_at from orders "
                    + "where (created_at, id) < ('%s', '%s') order by created_at desc, id desc limit 20")
                    .formatted(last.get("created_at"), last.get("id")));
        }
    }

    // ---- The cleanup indexes (docs/decisions.md) ------------------------------------------------

    /**
     * The tables the nightly cleanups delete from: 30 days kept, the oldest day deleted each night. A fresh table is in
     * perfect time order, which flatters BRIN; once vacuumed pages are reused, it is not. Same data, one table per index.
     */
    @Test
    void cleanup_indexes() {
        int perDay = 5_000;
        for (String kind : new String[] {"brin", "btree"}) {
            jdbc.execute("create table bench_" + kind + " (id bigint, at timestamptz) with (autovacuum_enabled = off)");
            jdbc.update("insert into bench_" + kind + " select n, now() - interval '30 days' + n * (interval '1 day' / " + perDay
                    + ") from generate_series(1, " + 30 * perDay + ") n");
            jdbc.execute("create index bench_" + kind + "_at on bench_" + kind + " using " + kind + " (at)");
            jdbc.execute("vacuum analyze bench_" + kind);
        }
        System.out.println("BENCH | 30 days, " + perDay + " rows a day: BRIN " + size("bench_brin_at") + ", B-tree " + size("bench_btree_at"));
        blocksToFindOldest("fresh, in time order");

        for (int night = 1; night <= 45; night++) {
            for (String kind : new String[] {"brin", "btree"}) {
                String table = "bench_" + kind;
                jdbc.update("delete from " + table + " where at < (select min(at) from " + table + ") + interval '1 day'");
                jdbc.execute("vacuum " + table); // as autovacuum would: the freed space is taken by the next rows
                jdbc.update("insert into " + table + " select n, (select max(at) from " + table + ") + n * (interval '1 day' / "
                        + perDay + ") from generate_series(1, " + perDay + ") n");
            }
        }
        for (String kind : new String[] {"brin", "btree"}) {
            jdbc.execute("vacuum analyze bench_" + kind);
        }
        blocksToFindOldest("after 45 nightly cleanups");
    }

    /** Pages read to find the oldest five days, which is what the nightly delete has to find, rows included. */
    private void blocksToFindOldest(String when) {
        for (String kind : new String[] {"brin", "btree"}) {
            String table = "bench_" + kind;
            String cutoff = jdbc.queryForObject("select (min(at) + interval '5 days')::text from " + table, String.class);
            List<String> plan = jdbc.queryForList("explain (analyze, buffers, costs off) select sum(id) from " + table
                    + " where at < '" + cutoff + "'", String.class);
            var buffers = java.util.regex.Pattern.compile("Buffers: shared(?: hit=(\\d+))?(?: read=(\\d+))?").matcher(String.join("\n", plan));
            if (!buffers.find()) {
                throw new IllegalStateException(String.join("\n", plan));
            }
            long pages = (buffers.group(1) == null ? 0 : Long.parseLong(buffers.group(1))) + (buffers.group(2) == null ? 0 : Long.parseLong(buffers.group(2)));
            long tablePages = jdbc.queryForObject("select pg_relation_size(?::regclass) / 8192", Long.class, table);
            System.out.printf("BENCH | %s | %s | %d pages read of %d%n", when, kind, pages, tablePages);
        }
    }

    private String size(String index) {
        return jdbc.queryForObject("select pg_size_pretty(pg_relation_size(?::regclass))", String.class, index);
    }

    // --------------------------------------------------------------------------------------------

    private void report(String label, String sql) {
        time(label, () -> jdbc.queryForList(sql).size());
    }

    private void time(String label, java.util.function.Supplier<Object> work) {
        double[] times = new double[RUNS];
        work.get(); // warm cache, so both sides are compared in memory
        Object result = null;
        for (int i = 0; i < RUNS; i++) {
            long start = System.nanoTime();
            result = work.get();
            times[i] = (System.nanoTime() - start) / 1e6;
        }
        Arrays.sort(times);
        System.out.printf("BENCH | %s | %.1f ms | result %s%n", label, times[RUNS / 2], result);
    }

    private static int execute(Connection c, String sql) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            return s.executeUpdate();
        }
    }

    private static int[] read(Connection c, String sql) throws SQLException {
        try (var s = c.prepareStatement(sql); var rs = s.executeQuery()) {
            rs.next();
            int[] row = new int[rs.getMetaData().getColumnCount()];
            for (int i = 0; i < row.length; i++) {
                row[i] = rs.getInt(i + 1);
            }
            return row;
        }
    }
}
