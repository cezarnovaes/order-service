# Order Service

[![CI](https://github.com/cezarnovaes/order-service/actions/workflows/ci.yml/badge.svg)](https://github.com/cezarnovaes/order-service/actions/workflows/ci.yml)

*[Leia em português](README.pt-BR.md)*

The backend of an online shop, built around what goes wrong in one: two people buying the last unit, a checkout
sent twice, a payment for an order that was just cancelled, a message broker that is down, a report that takes too long.

**Java 25 · Spring Boot 4 · PostgreSQL 18 · Kafka · Testcontainers · GitHub Actions · Terraform (AWS, validated, never deployed)**

![The demo page: 60 orders, 10 units, exactly 10 sales](docs/images/lab.png)

## Run it

You need Docker, and nothing else.

```bash
git clone https://github.com/cezarnovaes/order-service.git
cd order-service
docker compose up --build
```

Open **http://localhost:8080** and press the buttons. The first start takes a few minutes: it builds the image
and loads two years of sales from a real shop (36,000 sales, 780,000 order lines, [public data](src/main/resources/demo/README.md)).

| | |
|---|---|
| API reference (Swagger) | http://localhost:8080/swagger-ui.html |
| Demo logins, password `demo1234` | `ana@example.com` and `bruno@example.com` (customers), `admin@example.com` |
| Database | `localhost:5433`, database, user and password `orders` |

`scripts/smoke-test.sh` buys, pays and checks the report the way a client would. It uses the demo's logins, and needs bash (Git Bash on Windows) and `curl`; without `jq` it borrows one from Docker.

Is a port taken? Create a file named `.env` with, for example, `APP_PORT=8090`. The others are `DB_PORT`, `KAFKA_PORT`,
`MANAGEMENT_PORT`, `PROMETHEUS_PORT`, `ALERTMANAGER_PORT` and `GRAFANA_PORT`. To start over with fresh data: `docker compose down -v`.

## Six problems and how they are solved

| Problem | Solution | Measured or proven by |
|---|---|---|
| [Selling the same unit twice](docs/cases.md#1-selling-the-same-unit-twice) | Check and decrement in one `UPDATE` | 500 units, 1,000 buyers: a naive version sold 1,000, this sells 500 |
| [The customer clicks twice](docs/cases.md#2-the-customer-clicks-twice) | `Idempotency-Key`, enforced by a primary key | 32 simultaneous copies of a request create one order |
| [Money for a dead order](docs/cases.md#3-money-for-a-dead-order) | Row lock, plus a review list for what cannot be applied | Tests that force each one to arrive first |
| [Kafka is down](docs/cases.md#4-kafka-is-down) | Transactional outbox | CI starts without Kafka, then stops it, and keeps selling |
| [The slow report](docs/cases.md#5-the-slow-report) | A projection fed by events | Real sales: **185 ms to 103 ms**; 1 million generated orders: **703 ms to 22 ms** ([why](docs/cases.md#5-the-slow-report)) |
| [Does the money match?](docs/cases.md#6-does-the-money-match) | One statement instead of queries per line | 50,000 lines: **39 s to 1.3 s** |

[How the numbers were measured, and how to repeat it](docs/benchmarks.md). My favourite part is
[what the load test found](docs/cases.md#what-the-load-test-found) when every test was already green.

## How it fits together

```mermaid
flowchart LR
    client([Customer]) -- "place order" --> order
    gateway([Payment gateway]) -- "signed webhook" --> payment
    subgraph app [order-service]
        payment --> order
        order -- "reserve stock" --> catalog
        order -- "same transaction" --> outbox
        reporting
        reconciliation
    end
    outbox -- relay --> kafka[(Kafka)]
    kafka --> reporting
    order & catalog & payment & outbox & reporting & reconciliation --- pg[(PostgreSQL)]
```

One application, split by business area. Each package under [`com.cezar.orders`](src/main/java/com/cezar/orders)
is one area, and [a test](src/test/java/com/cezar/orders/ArchitectureTest.java) fails the build if they start to depend
on each other in circles. The reasons for this and other choices are in [docs/decisions.md](docs/decisions.md).

A good place to start reading: [`PlaceOrder`](src/main/java/com/cezar/orders/order/PlaceOrder.java), about 120 lines.

## Tests

```bash
./mvnw verify      # needs JDK 25 or newer, and a running Docker
```

Most of the 170-odd tests run against a real PostgreSQL and a real Kafka, because locks, unique keys and
consumer offsets are exactly what a mock would get wrong. The important ones start many threads at once and check that
the stock and the money still add up. The build fails below 90% of lines covered, and the alert rules have
[tests of their own](monitoring/alerts.test.yml).

## Watching it run

![Requests, response times, the outbox and database connections during the load test](docs/images/monitoring.png)

```bash
docker compose --profile monitoring up --build
```

adds Prometheus, Alertmanager and Grafana, with a dashboard at **http://localhost:3000**. [Alerts](monitoring/alerts.yml)
watch for what would otherwise go unnoticed, because sales carry on: events that do not reach Kafka, a sales report
that stops catching up, or a customer's money left three days in the review list. The demo's three newest double
charges are left there on purpose, so that last one fires if the stack runs for a few days; resolving them clears it. They gather at http://localhost:9093; to be told about them, add Slack or e-mail to
[alertmanager.yml](monitoring/alertmanager.yml).

Every response carries an `X-Request-Id`, and every log line of that request shows it, so one failure can be followed
through the logs. On AWS the logs are JSON, one object per line.

## Delivery

To run it without the sample data, start from an empty database (`docker compose down -v`) and put
`SPRING_PROFILES_ACTIVE=` (empty), `JWT_SECRET` and `PAYMENT_WEBHOOK_SECRET` (32 characters or more), plus `ADMIN_EMAIL`
and `ADMIN_PASSWORD` for the first administrator, in `.env`. On a database the demo filled, the application refuses to
start: its logins, administrator included, have a password printed above. The page at http://localhost:8080 belongs to
the demo and goes with it (the address then answers 401, like any API path without a token); the API and Swagger stay.

Every push to `main` [runs the tests, starts the stack without Kafka, buys something, does it again with Kafka stopped](.github/workflows/ci.yml),
scans the image for known vulnerabilities (Trivy; CodeQL reads the code in a [workflow of its own](.github/workflows/codeql.yml)),
and only then publishes the image it tested, with a signed attestation of where it came from (to the repository's package registry, private until someone deploys it). [`infra/`](infra) describes an AWS environment in Terraform, deployed by a
[manual workflow](.github/workflows/deploy.yml) that stores no AWS keys, is trusted by AWS only as it is on `main`, and
deploys only an image CI attested, by its digest. It starts without the demo data and logins unless asked to. It is validated in CI but has never been
applied, because it costs money.

## What it does not do

- Refunds: charges to refund are found and listed, but returning the money is the gateway's job.
- Confirming e-mail addresses: sign-up is deliberately basic. Requests per address are limited in front of the application,
  by the WAF in [infra/](infra/waf.tf); the application itself only caps how many password checks run at once.
  One customer can have at most ten unpaid orders (the demo allows more, so its buttons keep working), but those can
  hold many units, and invented customers could hold more.
- Revoking a login: a token stays valid for its 30 minutes, so a removed permission takes effect when it expires.
- Several warehouses: stock is one number per product, and a very hot product is limited to one sale at a time.

## License

Code: [MIT](LICENSE). Demo data: [CC BY 4.0](src/main/resources/demo/README.md).
