# Benchmarks

```bash
./mvnw test -Dtest=Benchmarks      # about 5 minutes, needs Docker
```

The code is [`Benchmarks.java`](../src/test/java/com/cezar/orders/Benchmarks.java): plain JDBC against PostgreSQL 18 in a
container, so the numbers compare SQL strategies and not this API's overhead. Each number is the median of five runs
after a warm-up, so data is already in memory. Measured on a 12-thread Windows 11 PC with Docker limited to 12 GB.

Read the proportions, not the milliseconds; yours will differ. What they leave out:

- The database is on the same machine. Over a network each round trip costs more, so the strategies that make many
  (retries, one query per line) would look worse still.
- The stock test is the worst case on purpose: every buyer wants the same product.
- The million orders are generated and spread evenly over a year. The demo's smaller data set is real.

The results are in [cases.md](cases.md), next to the problem each one is about.
