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

    private final PostgreSQLContainer postgres = new PostgreSQLContainer(Containers.POSTGRES);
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
        Flyway.configure().dataSource(pool).load().migrate();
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

    // ---- 4. Reconciling a settlement file ------------------------------------------------------

    @Test
    void reconciliation() {
        int size = 50_000;
        jdbc.update("""
                insert into payments (event_id, gateway_reference, order_id, amount, status, occurred_at)
                select 'e' || n, 'ch_' || n, gen_random_uuid(), 10, 'APPLIED', now() from generate_series(1, ?) n""", size);
        jdbc.execute("vacuum analyze payments");
        List<Object[]> file = new ArrayList<>();
        for (int n = 100; n < size + 100; n++) { // 99 unsettled, 99 unknown
            file.add(new Object[] {"ch_" + n, n % 1000 == 0 ? new BigDecimal("11.00") : new BigDecimal("10.00")});
        }

        time("one lookup per line (" + size + " lines)", () -> jdbc.execute((java.sql.Connection c) -> {
            // one connection and one prepared statement: the best case for this approach
            var one = new JdbcTemplate(new org.springframework.jdbc.datasource.SingleConnectionDataSource(c, true));
            java.util.Set<String> settled = new java.util.HashSet<>();
            int problems = 0;
            for (Object[] line : file) {
                settled.add((String) line[0]);
                List<BigDecimal> found = one.queryForList("select amount from payments where gateway_reference = ?", BigDecimal.class, line[0]);
                if (found.isEmpty() || found.getFirst().compareTo((BigDecimal) line[1]) != 0) {
                    problems++;
                }
            }
            for (String reference : one.queryForList("select gateway_reference from payments", String.class)) {
                if (!settled.contains(reference)) {
                    problems++;
                }
            }
            return problems;
        }));
        time("load + one statement (" + size + " lines)", () -> {
            jdbc.execute("create table if not exists bench_problems (reference text, recorded numeric, settled numeric)");
            jdbc.execute("truncate bench_problems");
            jdbc.execute("create table if not exists bench_lines (gateway_reference text primary key, amount numeric(14, 2) not null)");
            jdbc.execute("truncate bench_lines");
            jdbc.batchUpdate("insert into bench_lines values (?, ?)", file);
            return jdbc.update("""
                    insert into bench_problems
                    select s.gateway_reference, p.amount, s.amount from bench_lines s left join payments p using (gateway_reference)
                    where p.id is null or p.amount <> s.amount
                    union all
                    select gateway_reference, amount, null from payments p
                    where not exists (select 1 from bench_lines s where s.gateway_reference = p.gateway_reference)""");
        });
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
