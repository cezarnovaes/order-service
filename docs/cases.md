# Six problems

Each one states what goes wrong, what the code does about it, and what that costs.

## 1. Selling the same unit twice

Reading the stock, checking it and writing it back looks right and passes every test that runs alone. With two buyers,
both read "1 left" and both succeed.

```sql
update products set stock = stock - :quantity
where id = :id and active and stock >= :quantity
returning id, sku, name, price
```

[`StockService`](../src/main/java/com/cezar/orders/catalog/StockService.java) checks and decrements in one statement.
PostgreSQL locks the row for the update, and a second buyer's condition is evaluated again after the first commits.
No row returned means no stock. Because the price comes back from the same statement, it cannot change between the two.

| 1,000 buyers, 32 at a time, 500 units | Sold | Total time | p95 |
|---|---|---|---|
| Read, check, write | **1,000** | 1,083 ms | 133 ms |
| Optimistic locking with retries | 500 | 3,410 ms | 454 ms |
| `SELECT FOR UPDATE` | 500 | 913 ms | 116 ms |
| **Conditional `UPDATE`** | 500 | **592 ms** | **49 ms** |

Two related traps:

- **Deadlock.** Carts with products A, B and B, A would wait for each other. Every cart is sorted by product id first.
- **Lost update through JPA.** Renaming a product makes Hibernate write *all* columns, including a stock value read
  before someone else's sale. The column is mapped `updatable = false`.

**The cost:** buyers of one product queue for its row until the transaction ahead commits. Over HTTP, with everything on
one PC, 50 customers who order and pay get through:

| | Orders per second | p95 of an order | p95 of people just browsing |
|---|---|---|---|
| Buying 1,000 different products | 1,095 | 47 ms | 65 ms |
| All buying the same product | 429 | 158 ms | 55 ms |

That is the right trade for almost any shop; a ticket sale for a stadium would need the stock split over several rows.

## 2. The customer clicks twice

The order is saved, the response is lost, the app retries. The client sends an `Idempotency-Key`, and
[`PlaceOrder`](../src/main/java/com/cezar/orders/order/PlaceOrder.java) inserts it in the same transaction as the order:

```sql
insert into order_requests (customer_id, idempotency_key, fingerprint, order_id) values (...) on conflict do nothing
```

A simultaneous duplicate *blocks* on that insert. If the first request commits, the duplicate inserts nothing and returns
the first one's order. If it rolls back, for lack of stock, the duplicate takes over. There is no "in progress" state to
clean up after a crash. A hash of the cart catches a key reused for a different purchase, which answers 422.

**The cost:** one extra row per order.

## 3. Money for a dead order

An unpaid order holds stock, so it is cancelled after 30 minutes. A payment can arrive in that very second.
Payment, cancellation and expiry all lock the order row first, so one of them wins and the other sees the result.
The deadline decides, not the race. It is judged by when the gateway charged the customer, which it signs, so a payment
made in time still counts if our side was down when it first arrived; it has five minutes to get through, and the job
waits that long before cancelling. A payment charged too late, or arriving after those five minutes, is refused
(`TOO_LATE`) and the order is left for the job to cancel. Cancelling returns stock, which can fail, and the money has to
be recorded even then. Whichever instance runs first, the answer is the same, provided the instances' clocks agree to
within seconds (NTP); the grace is minutes, so a small skew decides nothing but the last second.

If the payment loses, the customer **was still charged**. Answering the webhook with an error makes the gateway retry for
days while nobody knows. So [`PaymentService`](../src/main/java/com/cezar/orders/payment/PaymentService.java) accepts
every authentic payment and records what it could not apply: cancelled order, too late, wrong amount, paid twice, unknown order. A charge reported a second
time for another order or amount is not a duplicate but a contradiction: it is logged as an error, and an alert watches for it.
`GET /api/v1/payments/review` lists them, and `POST /api/v1/payments/{id}/resolve` records who dealt with one and how.
One left there for three days sets off an alert.

The expiry job uses `FOR UPDATE SKIP LOCKED`: several instances share the work, and an order being paid right now is skipped.

## 4. Kafka is down

Saving an order and then sending an event fails in two ways: the event is lost if the process dies in between, or the
sale is lost if Kafka is down. Here the event is [a row written in the order's transaction](../src/main/java/com/cezar/orders/outbox/Outbox.java),
and a [relay](../src/main/java/com/cezar/orders/outbox/OutboxRelay.java) moves rows to Kafka afterwards.

- **Order.** A batch takes at most the oldest event of each order, so an event that fails holds back its own order's
  next events and nothing else. It is tried again after a growing pause, so events that always fail cannot fill every
  batch. An advisory lock keeps one relay active.
- **Starting up.** By default Spring creates topics and starts consumers once, while the application starts. Without a
  broker at that moment the application starts without its topics, and with automatic topic creation off they would
  never appear. [`KafkaConnection`](../src/main/java/com/cezar/orders/messaging/KafkaConnection.java)
  does both later, when Kafka answers.
- **Duplicates.** Dying between Kafka's confirmation and the commit sends an event again. The consumer stores the ids it
  has handled, in the transaction that uses them.
- **Poison.** A database error is retried, without limit rather than skipped, so a stuck consumer shows up as lag:
  down, busy, locked, but also a table missing in the middle of a deploy or a permission lost, which are about our side,
  not the message. A message that cannot be read, a value the database rejects, or a bug nobody foresaw goes to a
  dead-letter topic, where an alert sees it: retrying a bug for ever would stop a whole partition behind one message. The
  topic keeps them 30 days; once the cause is fixed, [`scripts/replay-dead-letters.sh`](../scripts/replay-dead-letters.sh)
  sends them through again, and the consumer drops any it had already counted.
- **An event that can never be sent.** Too big for Kafka, say. The relay never gives up on it, so it holds back its
  order's later events and keeps the lag alert firing, and an outage the next day would raise nothing new. Once
  someone has looked, it is parked, which lets the rest go on and moves it to an alert of its own (`EventsParked`):
  ```sql
  update outbox set parked_at = now() where id = 123;                                    -- set aside
  update outbox set parked_at = null, attempts = 0, next_attempt_at = now() where id = 123; -- send again once fixed
  delete from outbox where id = 123;                                                      -- give up: the report misses it
  ```
  Parking lets that order's later events overtake it; the consumer copes, because it only counts payments, once each. For the lag, [an alert](../monitoring/alerts.yml) fires when the report has not caught up once in five minutes.

**The cost:** up to half a second of delay, and a database transaction that stays open while Kafka confirms.

### What the load test found

All the tests were green, and then the load test left the report minutes behind. There were two reasons:

1. **The relay stood still for almost a minute.** Its query asked for "the oldest event of each order" with a subquery. The
   outbox is nearly always empty, so PostgreSQL planned for zero rows, and with 10,000 waiting it compared every event with
   every other one. The query now has no correlated subquery, run once per row. Delay between an order and its event in Kafka, at worst: **60 s
   before, 1.1 s after**.
2. **The consumer could not keep up.** I had configured it to confirm every message, thinking that safer. Thread dumps showed
   it always in the same place: confirming one message to Kafka and waiting for the answer, on one thread. It now confirms
   once per poll, which is Spring Kafka's default, on one thread per partition. A crash redelivers more events, which is
   harmless because duplicates are dropped anyway.

| 30 seconds of orders for one product, each one paid | Orders | Report complete after the last one |
|---|---|---|
| Confirming every message, one thread | 13,116 | 155 s |
| **Now** | 12,882 | **8 s** |

At the end, the units missing from the stock, the payments applied and the units in the report are the same number.
[Run it yourself](benchmarks.md#load-on-the-real-api).

## 5. The slow report

Best sellers of the year, from 1 million orders and 2 million lines:

| | 30 days | 365 days |
|---|---|---|
| Aggregating the orders | 226 ms | 703 ms |
| The same with an index on `paid_at` | 161 ms | 779 ms |
| **Reading the projection** | **4 ms** | **22 ms** |

That is a shop that sells 200 products again and again: the projection shrinks 27 order lines into one row. The demo's real
shop has about 4,600 products, and most sell a few times a day, so there are only about 1.8 lines per row. There the whole report
endpoint gains much less:

| Real sales, whole report | 30 days | 365 days |
|---|---|---|
| Aggregating the orders | 101 ms | 185 ms |
| **The report endpoint** | **35 ms** | **103 ms** |

So a projection is worth its complexity when many sales share a row. Measure before building one.

The index is the reflex, and it hardly helps: over a year *every* order matches, so there is nothing to skip. The work has
to be done earlier. [`SalesProjection`](../src/main/java/com/cezar/orders/reporting/SalesProjection.java) listens to
`OrderPaid` and keeps one row per product per day.

The order list has the same disease in another form. `OFFSET 990000` reads and throws away 990,000 rows:

| Position in the list | `OFFSET` | Keyset |
|---|---|---|
| 0 | 1.8 ms | 1.5 ms |
| 10,000 | 9.6 ms | 1.4 ms |
| 500,000 | 371 ms | 1.1 ms |
| 990,000 | **617 ms** | **1.2 ms** |

**The cost:** the report is about a second behind, and keyset paging cannot jump to page 37.

## 6. Does the money match?

Every day the gateway sends a file of what it settled. Comparing it line by line takes two queries per line: is this our
charge, and was it already settled on another day?
[`ReconciliationService`](../src/main/java/com/cezar/orders/reconciliation/ReconciliationService.java) loads the file into
a table and lets the database compare both sides in one statement.

| A file of 50,000 lines, after 600,000 earlier ones | |
|---|---|
| Queries per line | 39 s |
| Two queries and a hash map, storing nothing | 0.2 s |
| **The endpoint: check, store, compare, store the result** | **1.3 s** |

Nearly all of the 39 seconds are trips to the database. The hash map shows that the comparison is cheap wherever it is
done, as long as it is done once; what the endpoint spends its time on is storing the file, because tomorrow's file has
to be compared with it. (An earlier version took 2.3 s: an `exists` inside a `case` was again one lookup per line, only
hidden inside the database.)

The subtle part is midnight. A charge made at 23:59 may be settled in the next day's file, and a comparison day by day
reports it twice: missing today, unknown tomorrow. So a line is looked up among all payments, and a payment is missing only
if no other day's file has it either. A corrected file replaces the one before it, so nothing it took back counts any more.

Until tomorrow's file arrives, the charge is rightly listed as missing. When it arrives, every other day that shares a
charge with it is compared again, so yesterday's answer clears by itself, and a charge settled twice shows on both days.

**The cost:** that second look is part of the endpoint's time above, a few hundred milliseconds for a large file.
