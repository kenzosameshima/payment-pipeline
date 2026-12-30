# payment-pipeline

An event-driven order and payment pipeline built to explore the failure modes of distributed transactions:
duplicate messages, partial failures, participants that never answer, and broker downtime. Services coordinate
through Kafka (Redpanda locally) using the transactional outbox, idempotent consumers, and an orchestrated saga
with compensation and timeouts.

> Status: work in progress. Milestones 1 to 8 are done (hardened base, transactional outbox, idempotent consumers,
> order saga, failure injection, refunds with a double-entry ledger, observability and load testing, architecture write-up); see [docs/roadmap.md](docs/roadmap.md). Design decisions are in [docs/adr](docs/adr).

## Architecture

```
                 commands                                  events
Client --> Order Service --+--> payment.commands --> Payment Service --+--> payment.events --+--> Order Service (saga)
           (the saga)      |                                           |                     +--> Ledger Service
                           +--> inventory.commands --> Inventory Service --> inventory.events --> Order Service (saga)
```

Every service owns its database and publishes through a transactional outbox; every consumer applies each message
exactly once. The order service drives each order through payment and stock:

```
authorize payment --> reserve stock --> settle payment --> CONFIRMED
       |                    |                  |
   declined: REJECTED   short or silent:    rejected or silent:
                        void the payment    release the stock and void the payment
                        (CANCELLED)         (CANCELLED), or retry, then NEEDS_ATTENTION
```

If a step fails or never answers, the earlier steps are compensated. Settlement is the point of no return: it is
retried, never undone by the saga. Only an operator can give the money back, with a refund. See
[ADR 0003](docs/adr/0003-order-saga.md).

The payment service asks an external payment provider, here a simulator, to hold, take, release and refund the money. If an
answer is lost it asks again with the same idempotency key, so the money moves once. See
[ADR 0005](docs/adr/0005-payment-provider.md).

Every HTTP request needs a signed token, and every route that nobody allowed is denied. An order belongs to
the caller that placed it, and so does an idempotency key. Nobody makes a payment over HTTP: only the order saga does. See [ADR 0004](docs/adr/0004-http-authentication.md).

## Repository layout

| Path | Purpose |
|------|---------|
| `libs/messaging` | Shared building blocks: transactional outbox, processed-message record for exactly-once effects, retries and dead letters (Spring Boot auto-configuration) |
| `libs/observability` | Shared tracing: one trace per order, also across work that waits in a table (Spring Boot auto-configuration) |
| `libs/http-security` | Shared rules for the HTTP APIs: token verification, scopes per route, denied by default (Spring Boot auto-configuration) |
| `services/order-service` | Takes orders and drives each one through payment and stock as a saga, with compensation and timeouts (own PostgreSQL) |
| `services/payment-service` | Payment creation, authorization, settlement, declining, voiding and refunds; an HTTP API and a command consumer; publishes payment events (own PostgreSQL) |
| `services/provider-simulator` | Stands in for an external payment provider, with faults on demand; development and tests only |
| `services/inventory-service` | Stock per SKU and all-or-nothing reservations for orders, driven by commands (own PostgreSQL) |
| `services/ledger-service` | Consumes payment events and records settlements and refunds in an immutable double-entry journal, exactly once, with bounded retries and a dead-letter topic (own PostgreSQL) |
| `tools/reconciliation` | Compares orders, payments, the ledger and the payment provider, and reports every disagreement |
| `tests/system` | Runs the real services together, kills services, the broker and a database, and checks that every service still tells the same story |
| `tests/load` | Places orders at a steady rate and measures how long they take; with the bottleneck it found |
| `contracts` | One example of every Kafka message, which producers and consumers are both tested against |
| `database` | The rights of each service's database user, applied with the migrations |
| `kafka` | The broker's settings, topics, users and what each user may do |
| `docs/architecture.md` | How it fits together: architecture and sequence diagrams, trade-offs, and what the load tests found |
| `docs/adr` | Architecture decision records |
| `docs/operations.md` | How to watch the stack, find one order, and act on each alert |
| `observability` | Alert rules with their tests, and the Grafana dashboard |
| `scripts/dev-token.sh` | Mints tokens for the local stack, with a key pair it makes on first use |
| `scripts/dev-certs.sh` | Makes the certificate of the local broker, and the authority that the services trust |
| `docker-compose.observability.yml` | Adds Prometheus, Grafana and Jaeger to the local stack |
| `docker-compose.yml` | The local stack: the four services, the payment provider simulator, their four PostgreSQL databases, Redpanda and Redpanda Console |

## Running locally

Prerequisites: JDK 21, Docker, and a Bash with `openssl` (Git Bash has both on Windows).

```bash
# build and test everything (no global Maven install needed; the tests start containers, so Docker must be running)
./mvnw verify

# make the key pair that local tokens are signed with (once; it stays on this machine, in .dev-keys/)
scripts/dev-token.sh --keys

# make the certificate of the local broker (once a year; it stays on this machine, in .dev-certs/)
scripts/dev-certs.sh

# start the whole stack
docker compose up --build
```

The services see the public key only, and do not start without it. If you started the stack before making the key, run
`docker compose down`, then the three commands above. The same goes for the broker's certificate: the services get the certificate
of its authority, and only the broker sees its private key.

If your stack is from before the broker spoke TLS, run `scripts/dev-certs.sh` and then `docker compose up --build`. The broker and
the services get new containers; the databases, topics and messages stay. A Kafka client of your own needs the settings in the table.
Do the same when the certificate has expired, with `docker compose up --force-recreate`.

| What | Where |
|------|-------|
| Order API | http://localhost:8083 |
| Payment API | http://localhost:8080 |
| Payment provider simulator | http://localhost:8090 |
| Ledger balances | http://localhost:8081/api/v1/ledger/balances |
| Inventory (stock) | http://localhost:8082/api/v1/stock |
| Redpanda Console (from this machine only) | http://localhost:8089 |
| Kafka bootstrap (from the host) | `localhost:19092`, over TLS (`SASL_SSL`, trusting `.dev-certs/ca.pem`), with a user from `kafka/setup.sh` |

Try it: stock and price some items, then place an order and watch it move. Alice is a customer and Olga works here; a token lasts 15
minutes.

```bash
ALICE=$(scripts/dev-token.sh alice orders:write orders:read)
OLGA=$(scripts/dev-token.sh olga stock:operate prices:operate ledger:read orders:operate metrics:read)

curl -X PUT localhost:8082/api/v1/stock/WIDGET-1 -H "Authorization: Bearer $OLGA" \
  -H 'Content-Type: application/json' -d '{"available": 10}'
curl -X PUT localhost:8083/api/v1/prices/WIDGET-1/USD -H "Authorization: Bearer $OLGA" \
  -H 'Content-Type: application/json' -d '{"unitPrice": "62.75"}'
curl -X POST localhost:8083/api/v1/orders -H "Authorization: Bearer $ALICE" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-1' \
  -d '{"items":[{"sku":"WIDGET-1","quantity":2}],"currency":"USD"}'
curl -H "Authorization: Bearer $ALICE" localhost:8083/api/v1/orders/<id>       # AWAITING_PAYMENT ... CONFIRMED
curl -H "Authorization: Bearer $OLGA" localhost:8081/api/v1/ledger/balances    # the settled payment appears here
curl -X POST localhost:8083/api/v1/orders/<id>/refund -H "Authorization: Bearer $OLGA" \
  -H 'Content-Type: application/json' -d '{"note":"the customer sent it back"}'   # CANCELLING ... CANCELLED
curl -H "Authorization: Bearer $OLGA" localhost:8083/actuator/prometheus       # metrics need a token too
```

To see what happens inside, start the stack with metrics, alerts, traces and a dashboard as described in
[Operating the pipeline](docs/operations.md).

Each service has its own README: [order](services/order-service/README.md),
[payment](services/payment-service/README.md), [inventory](services/inventory-service/README.md),
[ledger](services/ledger-service/README.md), [provider simulator](services/provider-simulator/README.md),
[reconciliation tool](tools/reconciliation/README.md), [messaging library](libs/messaging/README.md), [observability library](libs/observability/README.md), [HTTP security library](libs/http-security/README.md).
