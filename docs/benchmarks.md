# Benchmarks

```bash
./mvnw test -Dtest=Benchmarks               # SQL strategies, about 5 minutes
./mvnw test -Dtest=ApplicationBenchmarks    # the application on real data, about 7 minutes
```

[`Benchmarks`](../src/test/java/com/cezar/orders/Benchmarks.java) is plain JDBC against PostgreSQL 18 in a container, to
compare SQL strategies without this API's overhead: stock, paging, and the report over a million generated orders.
[`ApplicationBenchmarks`](../src/test/java/com/cezar/orders/ApplicationBenchmarks.java) calls the real endpoints, for
reconciliation and for the report on the demo's real sales. Each number is the median of five runs
after a warm-up, so data is already in memory. Measured on a 12-thread Windows 11 PC with Docker limited to 12 GB.

Read the proportions, not the milliseconds; yours will differ. What they leave out:

- The database is on the same machine. Over a network each round trip costs more, so the strategies that make many
  (retries, one query per line) would look worse still.
- The stock test is the worst case on purpose: every buyer wants the same product.
- The million orders are generated and spread evenly over a year. Real sales are
  far more scattered, which makes the projection look worse: [both are shown](cases.md#5-the-slow-report).

## Load on the real API

The stock table compares SQL. For the whole path (HTTP, security, JSON, four tables),
[`load-test.js`](../scripts/load-test.js) makes 50 customers, each with an account, place and pay orders for 30 seconds against the running demo:

```bash
HOT=true docker compose --profile load run --rm k6     # HOT=false spreads the orders over 1,000 products
```

k6, the application, PostgreSQL, Kafka and the monitoring all run on the same PC (Intel i5-12400F, 24 GB), so they
compete for it; on separate machines the absolute numbers would be higher. The two tables in cases.md come from one
session. It ends by checking that nothing was lost: units out of stock, payments and units in the report must agree. It also measures
how long the report takes to catch up. The numbers vary by about 15% from run to run on a quiet PC (a build or a second stack running at the same time lowers
them by half), and are from a warm application: the first run after starting is about three
times slower, while Java compiles the code.

All results are in [cases.md](cases.md), next to the problem each one is about.
