# Decisions

What was chosen, over what, and when that would stop being right.

### One application, not microservices
Orders, stock and payments change together, and one database transaction keeps them consistent for free. Split apart they
would need sagas and compensation to get back the same guarantee. The packages do not depend on each other in circles, and
reporting already learns about orders only through events. It is the first that could leave, though not for free: it still
reads product names from the catalog's table, as reconciliation reads payments. Java imports are checked by a test; SQL is not.
**Reconsider when** separate teams need to release separately.

### Packages by business area, not by layer
`order/` holds the controller, the logic and the data access of orders. A change to orders touches one folder, and most
classes can be package-private, so the compiler stops other areas from using them.

### JPA for entities, SQL for everything that competes
Hibernate is comfortable for loading an order and changing its state. Stock, idempotency and reconciliation depend on
exactly which statement runs and what it locks, so they are written in SQL where that can be seen.

### `READ COMMITTED` and explicit locks, not `SERIALIZABLE`
`SERIALIZABLE` would be simpler to reason about, but fails transactions under contention and every caller must retry. The
few places that compete are known and tested. **Reconsider when** they stop being few.

### A hand-written outbox, not Debezium or Spring Modulith
Debezium reads the database log: lower delay, but another system to run. Spring Modulith's event registry would save
code; writing the relay made ordering and failure explicit. **Reconsider when** half a second of delay is too much.

### Kafka, for one consumer
An in-process listener would do for a single report. Kafka is here because the second consumer (e-mail, invoices, the
warehouse) should not require touching the order code. It is the piece to remove first if that never comes.

### UUIDv7 for order ids
A sequence tells customers how many orders exist; a random UUID scatters index writes. Version 7 starts with the time, so
new rows go to the end of the index. It does reveal when the order was created, which the customer knows anyway.

### Tokens signed with a shared secret
The service both issues and checks its tokens, so HS256 is enough. **Reconsider when** another service has to check them:
then RS256 and an identity provider. Checking its tokens would be configuration; the real work is matching its users to our
accounts, because today the token carries our account id.

### SQL stays out of controllers
A controller turns HTTP into a call and the result into JSON. Queries live in a repository or a service, where they can be
found, reused and tested, and [a test](../src/test/java/com/cezar/orders/ArchitectureTest.java) fails the build if a
controller reaches for `JdbcClient` or the `EntityManager`. The demo page is the one exception, and nothing depends on it.

### Unique constraints decide, not checks beforehand
"Does this SKU exist? No? Insert it" lets two requests both see "no". The insert itself is the check: sign-up uses
`on conflict do nothing`, products translate the unique violation into `DUPLICATE_SKU`, and the race is tested.

### Indexes for the cleanups: B-tree, built concurrently (BRIN was a mistake)
The nightly deletes find old rows by time. The fourth migration used BRIN, which stores the time range of each block of
rows: 24 kB instead of 3 MB for 30 days of rows, on the idea that these tables only grow at the end, in time order. The
cleanups themselves break that idea. Once the oldest rows are deleted and vacuumed, new rows fill the freed pages at the
front, and a BRIN range only ever widens, so after a few weeks every range covers old and new times. Measured on 30 days
of 5,000 rows each (`Benchmarks#cleanup_indexes`), finding the oldest five days:

| | BRIN | B-tree |
|---|---|---|
| Fresh table, in time order | 258 of 811 pages | 207 of 811 pages |
| After 45 nightly cleanups | 813 of 811 pages (all of it) | 208 of 811 pages |

The fifth and sixth migrations replace them with B-trees, and the seventh drops them. Results were never wrong, only slow; the lesson is to benchmark the
table as it will be after months of the workload, not as it is on the first day. Both migrations build with
`CONCURRENTLY`, which does not block writes, so they are safe on a large live table. The indexes of the third migration
were not: they went in while those tables were still empty.

### Migrations: a lock timeout by default, and safe to run twice
Flyway gets connections of its own (`spring.flyway.user`), with a lock timeout of 10 seconds instead of the pool's 5. An
`ALTER TABLE` stuck behind a long transaction would otherwise wait, and every request on that table would queue behind
it; with the timeout the migration fails, the new version does not start, and the old one keeps serving. Only the files
that build or drop an index `CONCURRENTLY` lift it, because waiting for old transactions is what they are made for.

#### When a migration fails halfway
Those files cannot run in a transaction, so a failure leaves whatever was done. Each one builds a single index and drops
it first, so a run cut short (a health check killing the deploy) simply builds it again on the next start. A statement
that failed is also recorded as failed, and Flyway refuses to start until that record goes: fix the cause, then start
once with `APP_MIGRATION_REPAIR_FIRST=true` (`MigrationTest` stages both cases). The fourth migration predates this
rule: it builds two indexes and does not drop them first, so if it fails on a new database, restarting fails again on
the index it left. Drop both, then start once with repair-first:
```sql
drop index if exists order_requests_created_brin, processed_events_processed_brin;
```
Its indexes are gone since the seventh, and an applied migration cannot be edited without changing its checksum.

The eighth swaps a CHECK constraint in one step, which reads the whole `payments` table while holding its strongest
lock: the lock timeout bounds the wait for that lock, not the time it is held. At this size that is milliseconds. On a
big table the next one should be added `not valid` (instant, checks new rows only), and checked by a following
migration with `validate constraint`, which reads the table without blocking writes.

### Real databases in tests
H2 has neither `SKIP LOCKED` behaviour nor partial indexes nor advisory locks like PostgreSQL's, so a green test there
proves little. Containers cost about 30 seconds per build.

### AWS: one EC2 instance, not ECS, MSK and a load balancer
About 40 dollars a month instead of several hundred, for a demonstration that tolerates downtime. Only CloudFront can
reach it, the database has no public address, and there is no SSH. Two gaps a real shop would close: CloudFront talks to
the instance over HTTP, and everything stops if the instance does. A third: "only CloudFront" means anyone's CloudFront,
until the application checks a secret header.

### Deploying: an image digest, through a document that can do nothing else
The workflow could send any shell command with `AWS-RunShellScript`, so whoever controls it would be root on the instance and
could read every secret. It may only run a Systems Manager document that runs the deploy script with a value matching an
image digest, checked by AWS as well. `latest` is not accepted, because it can point to a different image tomorrow, and the
actions in the workflows are pinned to commit SHAs, and container images to digests, for the same reason.
Dependabot proposes the updates once a month, and CI tests them like any other change.

The deploy script and the compose file travel inside that document, not in the instance's start-up script. The start-up
script runs once, when the instance is created, so a setting kept there (the database address, the demo profile) would
change in Terraform and never on the server. Now a change is applied with Terraform and reaches the server at the next deploy.

Pinning keeps an image from changing under us, not from having holes. CI scans the tested image with Trivy and fails on a
HIGH or CRITICAL vulnerability that already has a fix, before anything is published; the first scan found nine in Alpine's
OpenSSL and BusyBox, and three in compression libraries Kafka's client brought in. The image now upgrades its Alpine packages
when it is built, and the pom pins the fixed library versions until a Kafka release brings them.
