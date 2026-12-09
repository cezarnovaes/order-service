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
| Read, check, write | **1,000** | 1,183 ms | 157 ms |
| Optimistic locking with retries | 500 | 4,143 ms | 641 ms |
| `SELECT FOR UPDATE` | 500 | 996 ms | 113 ms |
| **Conditional `UPDATE`** | 500 | **659 ms** | **64 ms** |

Two related traps:

- **Deadlock.** Carts with products A, B and B, A would wait for each other. Every cart is sorted by product id first.
- **Lost update through JPA.** Renaming a product makes Hibernate write *all* columns, including a stock value read
  before someone else's sale. The column is mapped `updatable = false`.

**The cost:** buyers of one product queue for its row until the transaction ahead commits. That is the right trade for
almost any shop; a ticket sale for a stadium would need the stock split over several rows.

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
`GET /api/v1/payments/review` lists them.

The expiry job uses `FOR UPDATE SKIP LOCKED`: several instances share the work, and an order being paid right now is skipped.

## 4. Kafka is down

Saving an order and then sending an event fails in two ways: the event is lost if the process dies in between, or the
sale is lost if Kafka is down. Here the event is [a row written in the order's transaction](../src/main/java/com/cezar/orders/outbox/Outbox.java),
and a [relay](../src/main/java/com/cezar/orders/outbox/OutboxRelay.java) moves rows to Kafka afterwards.

- **Order.** A batch takes at most the oldest event of each order, so an event that fails holds back its own order's
  next events and nothing else. An advisory lock keeps one relay active.
- **Duplicates.** Dying between Kafka's confirmation and the commit sends an event again. The consumer stores the ids it
  has handled, in the transaction that uses them.
- **Poison.** A message that cannot be understood goes to a dead-letter topic. A database outage is retried without limit.

**The cost:** up to half a second of delay, and a database transaction that stays open while Kafka confirms.

## 5. The slow report

Best sellers of the year, from 1 million orders and 2 million lines:

| | 30 days | 365 days |
|---|---|---|
| Aggregating the orders | 172 ms | 554 ms |
| The same with an index on `paid_at` | 129 ms | 616 ms |
| **Reading the projection** | **5 ms** | **14 ms** |

The index is the reflex, and it hardly helps: over a year *every* order matches, so there is nothing to skip. The work has
to be done earlier. [`SalesProjection`](../src/main/java/com/cezar/orders/reporting/SalesProjection.java) listens to
`OrderPaid` and keeps one row per product per day.

The order list has the same disease in another form. `OFFSET 990000` reads and throws away 990,000 rows:

| Position in the list | `OFFSET` | Keyset |
|---|---|---|
| 0 | 2.1 ms | 1.8 ms |
| 10,000 | 8.7 ms | 1.9 ms |
| 500,000 | 254 ms | 1.6 ms |
| 990,000 | **582 ms** | **1.3 ms** |

**The cost:** the report is about a second behind, and keyset paging cannot jump to page 37.

## 6. Does the money match?

Every day the gateway sends a file of what it settled. Comparing it line by line is one query per line.
[`ReconciliationService`](../src/main/java/com/cezar/orders/reconciliation/ReconciliationService.java) loads the file into
a table in batches and lets the database compare both sides in one statement.

| 50,000 lines | |
|---|---|
| One query per line | 21.3 s |
| **Load, then one join** | **0.2 s** |

The subtle part is midnight. A charge made at 23:59 may be settled in the next day's file. Filtering payments by date
before joining reports it as money we never recorded. So the period only limits the search for payments *missing from*
the file.
