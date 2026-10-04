# payment-pipeline

An event-driven payment pipeline built to explore the failure modes of distributed
transactions: duplicate messages, partial failures and broker downtime. Services
coordinate through Kafka (Redpanda locally) using the transactional outbox pattern,
idempotent consumers and a saga with compensation.

> Status: work in progress. Milestones 1 (hardened base), 2 (transactional outbox) and 3 (idempotent
> consumers) are done;
> see [docs/roadmap.md](docs/roadmap.md). Design decisions are in [docs/adr](docs/adr).

## Target architecture

```
Client -> Order Service --+
                          +-- Kafka --> Payment Service --> Inventory Service
          outbox table ---+                   |
                                     Notification / Ledger consumer
```

Flow: order created -> payment authorized -> inventory reserved -> payment settled.
If a step fails, earlier steps are compensated (stock released, payment voided).

## Repository layout

| Path | Purpose |
|------|---------|
| `libs/messaging` | Shared building blocks: transactional outbox, processed-message record for exactly-once effects, retries and dead letters (Spring Boot auto-configuration) |
| `services/payment-service` | Payment creation, authorization and settlement with idempotent processing; publishes payment events through a transactional outbox (Spring Boot, PostgreSQL, Flyway, Kafka) |
| `services/ledger-service` | Consumes payment events and keeps settled totals per currency, exactly once, with bounded retries and a dead-letter topic (Spring Boot, own PostgreSQL, Kafka) |
| `services/inventory-service` | Stock per SKU and all-or-nothing reservations for orders, driven by commands (Spring Boot, own PostgreSQL, Kafka) |
| `docs/adr` | Architecture decision records |
| `docker-compose.yml` | Local stack: both services, their PostgreSQL databases, Redpanda and Redpanda Console |

## Running locally

Prerequisites: JDK 21 and Docker.

```bash
# build and test everything (no global Maven install needed)
./mvnw verify

# start Postgres, Redpanda and the payment service
docker compose up --build
```

- Payment API: http://localhost:8080
- Redpanda Console: http://localhost:8089
- Kafka bootstrap (from the host): `localhost:19092`

See [services/payment-service/README.md](services/payment-service/README.md) for the API.
