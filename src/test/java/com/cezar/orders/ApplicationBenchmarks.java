package com.cezar.orders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cezar.orders.support.IntegrationTest;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * Measures the application itself, through its API and on the demo data. Run it with
 * {@code ./mvnw test -Dtest=ApplicationBenchmarks}.
 */
@ActiveProfiles("demo")
class ApplicationBenchmarks extends IntegrationTest {

    private static final int RUNS = 5;

    @Autowired
    JdbcTemplate sql;
    @Autowired
    DataSource pool;

    private interface Work {
        Object run(int round) throws Exception;
    }

    private static void time(String label, Work work) throws Exception {
        double[] times = new double[RUNS];
        work.run(-1); // warm up
        Object result = null;
        for (int i = 0; i < RUNS; i++) {
            long start = System.nanoTime();
            result = work.run(i);
            times[i] = (System.nanoTime() - start) / 1e6;
        }
        Arrays.sort(times);
        System.out.printf("BENCH | %s | %.0f ms | result %s%n", label, times[RUNS / 2], result);
    }

    @Test
    void sales_report_on_real_sales() throws Exception {
        sql.execute("vacuum analyze");
        System.out.println("items " + sql.queryForObject("select count(*) from order_items", Long.class)
                + ", projection rows " + sql.queryForObject("select count(*) from daily_product_sales", Long.class));
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        for (int days : new int[] {30, 365}) {
            LocalDate from = today.minusDays(days);
            String sold = """
                     from orders o join order_items i on i.order_id = o.id join products p on p.id = i.product_id
                    where o.status in ('PAID', 'SHIPPED') and o.paid_at >= '%s' group by""".formatted(from);
            time(days + " days, the report's two queries on the orders", round ->
                    sql.queryForList("select (o.paid_at at time zone 'UTC')::date as day, sum(i.quantity), sum(i.quantity * i.unit_price)"
                            + sold + " 1 order by 1").size()
                    + sql.queryForList("select p.id, p.sku, p.name, sum(i.quantity), sum(i.quantity * i.unit_price) as revenue"
                            + sold + " 1, 2, 3 order by revenue desc, 1 limit 10").size());
            time(days + " days, the report endpoint", round -> mvc.perform(get("/api/v1/reports/sales")
                            .param("from", from.toString()).param("to", today.toString()).with(admin()))
                    .andExpect(status().isOk()).andReturn().getResponse().getStatus());
        }
    }

    /** A file of 50,000 lines, after thirty days of files with 20,000 lines each. */
    @Test
    void reconciliation() throws Exception {
        Instant first = Instant.parse("2001-01-01T00:00:00Z");
        sql.update("""
                insert into payments (event_id, gateway_reference, order_id, amount, status, occurred_at)
                select 'bench' || n, 'bench' || n, gen_random_uuid(), 10, 'APPLIED',
                       timestamptz '2001-01-01 01:00Z' + least(n / 20000, 30) * interval '1 day'
                from generate_series(0, 649999) n""");
        for (int day = 0; day < 30; day++) {
            sql.update("""
                    with run as (insert into settlement_runs (checksum, period_from, period_to, line_count)
                                 values ('bench', ?::timestamptz, ?::timestamptz, 20000) returning id)
                    insert into settlement_lines select run.id, 'bench' || n, 10 from run, generate_series(?::int, ?::int) n""",
                    first.plus(Duration.ofDays(day)).toString(), first.plus(Duration.ofDays(day + 1)).toString(),
                    day * 20000, day * 20000 + 19999);
        }
        sql.execute("vacuum analyze");
        Instant from = first.plus(Duration.ofDays(30));
        Instant to = from.plus(Duration.ofDays(1));
        // 100 payments not settled, 100 settled that we do not know, 50 with another amount
        Map<String, BigDecimal> file = IntStream.range(600_100, 650_100).boxed()
                .collect(Collectors.toMap(n -> "bench" + n, n -> new BigDecimal(n % 1000 == 0 ? "11.00" : "10.00")));
        String csv = file.entrySet().stream().map(e -> e.getKey() + "," + e.getValue())
                .collect(Collectors.joining("\n", "gateway_reference,amount\n", ""));

        time("one query per line", round -> {
            int problems = 0;
            try (Connection c = pool.getConnection();
                 PreparedStatement payment = c.prepareStatement("select amount from payments where gateway_reference = ?");
                 PreparedStatement elsewhere = c.prepareStatement("select 1 from settlement_lines where gateway_reference = ? limit 1")) {
                for (var line : file.entrySet()) {
                    payment.setString(1, line.getKey());
                    elsewhere.setString(1, line.getKey());
                    try (ResultSet p = payment.executeQuery(); ResultSet e = elsewhere.executeQuery()) {
                        if (!p.next() || p.getBigDecimal(1).compareTo(line.getValue()) != 0 || e.next()) {
                            problems++;
                        }
                    }
                }
            }
            return problems + unsettled(file.keySet(), from, to);
        });

        time("two queries and a hash map, nothing stored", round -> {
            int problems = 0;
            String[] references = file.keySet().toArray(String[]::new);
            Map<String, BigDecimal> recorded = new HashMap<>();
            sql.query("select gateway_reference, amount from payments where gateway_reference = any (?)",
                    rs -> {
                        recorded.put(rs.getString(1), rs.getBigDecimal(2));
                    }, (Object) references);
            Set<String> elsewhere = new HashSet<>(sql.queryForList(
                    "select gateway_reference from settlement_lines where gateway_reference = any (?)", String.class, (Object) references));
            for (var line : file.entrySet()) {
                BigDecimal amount = recorded.get(line.getKey());
                if (amount == null || amount.compareTo(line.getValue()) != 0 || elsewhere.contains(line.getKey())) {
                    problems++;
                }
            }
            return problems + unsettled(file.keySet(), from, to);
        });

        // The real thing: parse, check and store the file, compare, store the result. A different number of
        // line breaks at the end makes every upload a corrected file, so no step is skipped.
        time("the reconciliation endpoint", round -> mvc.perform(post("/api/v1/reconciliations")
                        .param("from", from.toString()).param("to", to.toString()).with(admin())
                        .contentType("text/csv").content((csv + "\n".repeat(round + 2)).getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()
                .replaceAll("(?s).*\"discrepancyCount\":(\\d+).*", "$1"));
    }

    private int unsettled(Set<String> settled, Instant from, Instant to) {
        List<String> recorded = sql.queryForList(
                "select gateway_reference from payments where occurred_at >= ?::timestamptz and occurred_at < ?::timestamptz",
                String.class, from.toString(), to.toString());
        return (int) recorded.stream().filter(reference -> !settled.contains(reference)).count();
    }
}
