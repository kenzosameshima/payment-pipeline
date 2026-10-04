# payment-pipeline

An event-driven payment pipeline built to explore the failure modes of distributed
transactions: duplicate messages, partial failures and broker downtime. Services
coordinate through Kafka (Redpanda locally) using the transactional outbox pattern,
idempotent consumers and a saga with compensation.

> Status: early work in progress. See [docs/roadmap.md](docs/roadmap.md).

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
| `services/payment-service` | Payment creation, authorization and settlement with idempotent processing (Spring Boot, PostgreSQL, Flyway) |
| `docker-compose.yml` | Local infrastructure: PostgreSQL, Redpanda, Redpanda Console, payment-service |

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
