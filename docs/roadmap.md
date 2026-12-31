# Roadmap

Each milestone is shippable on its own.

1. **Harden the base.** *(done)* Testcontainers (PostgreSQL) instead of H2, concurrency tests
   (many parallel requests with one idempotency key must execute exactly once),
   Micrometer + Prometheus metrics.
2. **Transactional outbox.** *(done, see [ADR 0001](adr/0001-transactional-outbox.md))* Payment state change and outgoing event are written in one
   database transaction; a relay publishes to Kafka. Solves the dual-write problem.
3. **Idempotent consumers.** *(done, see [ADR 0002](adr/0002-idempotent-consumers-retries-and-dead-letters.md))*
   Processed-messages table, retries with backoff, dead-letter topic.
4. **Order and Inventory services with a saga.** *(done, see [ADR 0003](adr/0003-order-saga.md))*
   Compensation on failure and timeouts for stuck steps.
5. **Failure-injection tests.** *(done, see [the system tests](../tests/system/README.md) and [ADR 0006](adr/0006-reconciliation.md))*
   Kill a service mid-flow, duplicate messages, broker and database downtime, reprocessing of dead letters,
   and a reconciliation of all services with the payment provider.
6. **Refunds and a double-entry ledger.** *(done, see [ADR 0007](adr/0007-double-entry-ledger.md) and [ADR 0003](adr/0003-order-saga.md))*
   An operator gives the money of an order back, once and in full; every settlement and refund is an immutable, balanced entry.
7. **Observability and load testing.** *(done, see [ADR 0008](adr/0008-distributed-tracing.md), [Operating the pipeline](operations.md) and [the load test](../tests/load/README.md))*
   OpenTelemetry traces across services, alerts, a Grafana dashboard, and a k6 run with one documented bottleneck and fix.
8. **Write-up.** *(done, see [Architecture and trade-offs](architecture.md))*
   Architecture and sequence diagrams, trade-offs (saga vs 2PC, at-least-once delivery plus idempotency).
