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
one PC, 50 clients get through:

| | Orders per second | p95 |
|---|---|---|
| Buying 1,000 different products | 1,400 | 64 ms |
| All buying the same product | 300 | 288 ms |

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

If the payment loses, the customer **was still charged**. Answering the webhook with an error makes the gateway retry for
days while nobody knows. So [`PaymentService`](../src/main/java/com/cezar/orders/payment/PaymentService.java) accepts
every authentic payment and records what it could not apply: cancelled order, wrong amount, paid twice, unknown order.
`GET /api/v1/payments/review` lists them, and `POST /api/v1/payments/{id}/resolve` records who dealt with one and how.

The expiry job uses `FOR UPDATE SKIP LOCKED`: several instances share the work, and an order being paid right now is skipped.

## 4. Kafka is down

Saving an order and then sending an event fails in two ways: the event is lost if the process dies in between, or the
sale is lost if Kafka is down. Here the event is [a row written in the order's transaction](../src/main/java/com/cezar/orders/outbox/Outbox.java),
and a [relay](../src/main/java/com/cezar/orders/outbox/OutboxRelay.java) moves rows to Kafka afterwards.

- **Order.** A batch takes at most the oldest event of each order, so an event that fails holds back its own order's
  next events and nothing else. It is tried again after a growing pause, so events that always fail cannot fill every
  batch. An advisory lock keeps one relay active.
- **Starting up.** By default Spring creates topics and starts consumers once, while the application starts, and a missing
  broker stops it from starting at all. [`KafkaConnection`](../src/main/java/com/cezar/orders/messaging/KafkaConnection.java)
  does both later, when Kafka answers.
- **Duplicates.** Dying between Kafka's confirmation and the commit sends an event again. The consumer stores the ids it
  has handled, in the transaction that uses them.
- **Poison.** A message that cannot be understood goes to a dead-letter topic. A database outage is retried without limit.

**The cost:** up to half a second of delay, and a database transaction that stays open while Kafka confirms.

## 5. The slow report

Best sellers of the year, from 1 million orders and 2 million lines:

| | 30 days | 365 days |
|---|---|---|
| Aggregating the orders | 226 ms | 703 ms |
| The same with an index on `paid_at` | 161 ms | 779 ms |
| **Reading the projection** | **4 ms** | **22 ms** |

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

Every day the gateway sends a file of what it settled. Comparing it line by line is one query per line.
[`ReconciliationService`](../src/main/java/com/cezar/orders/reconciliation/ReconciliationService.java) loads the file into
a table in batches and lets the database compare both sides in one statement.

| 50,000 lines | |
|---|---|
| One query per line, on one prepared statement | 22.7 s |
| **Load, then one statement** | **0.2 s** |

Both are honest attempts at the same job, in both directions. Nearly all of the difference is 50,000 trips to the database.

The subtle part is midnight. A charge made at 23:59 may be settled in the next day's file, and a comparison day by day
reports it twice: missing today, unknown tomorrow. So a line is looked up among all payments, and a payment is missing only
if no other day's file has it either.

**The cost:** if tomorrow's file has not arrived yet, the charge is listed as missing until today's file is loaded again.
