# Payment Processing API

REST API for payment creation, authorization, and settlement with idempotent processing guarantees, optimistic locking and standardized error handling. It is the first service of the [payment-pipeline](../../README.md).

## Quick Start

### Prerequisites

- JDK 21+
- Docker (PostgreSQL for local runs, and for the integration tests via Testcontainers)

The Maven wrapper at the repository root (`./mvnw`) is used for builds; no global Maven is needed.

### Option 1: Docker Compose (Recommended)

From the repository root:

```bash
docker compose up --build
```

The API starts on `http://localhost:8080` and PostgreSQL is configured automatically.

### Option 2: Local Development

1. **Start PostgreSQL:**
   ```bash
   docker compose up -d postgres
   ```

2. **Run the application** (from the repository root):
   ```bash
   ./mvnw -pl services/payment-service spring-boot:run
   ```

3. **Verify it's running:**
   ```bash
   curl http://localhost:8080/actuator/health
   ```

### Operational endpoints

| Endpoint | Purpose |
|----------|---------|
| `/actuator/health/liveness`, `/actuator/health/readiness` | Kubernetes-style probes |
| `/actuator/prometheus` | Prometheus scrape endpoint |

Business metrics: `payments_idempotency_total{operation,outcome}` (`executed`, `replayed`,
`in_progress`) and `payments_transitions_total{status}`. Both count only after the transaction
commits, so a failed commit is never reported as success.

## API Usage

All endpoints require the `Idempotency-Key` header to ensure idempotent processing.

### Create Payment

```bash
curl -X POST http://localhost:8080/api/v1/payments \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: unique-key-001" \
  -d '{
    "merchantReference": "ORDER-1001",
    "amount": 125.50,
    "currency": "USD"
  }'
```

Response:
```json
{
  "paymentId": "550e8400-e29b-41d4-a716-446655440000",
  "merchantReference": "ORDER-1001",
  "amount": 125.5000,
  "currency": "USD",
  "status": "CREATED",
  "createdAt": "2026-04-10T10:15:30.123456Z",
  "authorizedAt": null,
  "settledAt": null,
  "updatedAt": "2026-04-10T10:15:30.123456Z"
}
```

Amounts accept at most 15 integer digits and 4 decimal places (the `NUMERIC(19,4)` column);
anything more precise is rejected with `VALIDATION_ERROR` instead of being rounded silently.
Amounts are always returned at the stored scale (`125.5000`) and timestamps in UTC with
microsecond precision, so a replayed response is identical to the original, byte for byte.

### Authorize Payment

```bash
curl -X POST http://localhost:8080/api/v1/payments/550e8400-e29b-41d4-a716-446655440000/authorize \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: unique-key-002" \
  -d '{
    "authorizationCode": "AUTH-20260410-001"
  }'
```

### Settle Payment

```bash
curl -X POST http://localhost:8080/api/v1/payments/550e8400-e29b-41d4-a716-446655440000/settle \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: unique-key-003" \
  -d '{
    "settlementReference": "SET-20260410-001"
  }'
```

## Technology Stack

- **Java 21**
- **Spring Boot 3.5** — Framework for REST APIs
- **Spring Data JPA** — Data persistence layer
- **PostgreSQL 16** — Relational database
- **Flyway** — Database migrations
- **Apache Kafka API (Redpanda locally)** — Event streaming, through Spring for Apache Kafka
- **JUnit 5, Mockito, Testcontainers** — Testing
- **Maven** — Build tool

## Project Structure

```
src/
├── main/
│   ├── java/com/example/payments/
│   │   ├── api/              # REST controllers, DTOs, error handlers
│   │   ├── service/          # Business logic, idempotency, mappers
│   │   ├── events/           # Payment event types and the recording of events in the outbox
│   │   ├── repository/       # JPA repositories
│   │   ├── domain/           # Entities, enums
│   │   └── config/           # Spring configuration
│   └── resources/
│       └── db/migration/     # Flyway SQL migrations
└── test/
    └── java/com/example/payments/
        ├── api/              # HTTP-level concurrency tests
        ├── events/           # Event recording, atomicity and Kafka delivery tests
        ├── service/          # Unit and persistence tests for services
        └── repository/       # Integration tests for repositories
```

## Payment State Machine

```
CREATED --[authorize]--> AUTHORIZED --[settle]--> SETTLED
```

Invalid transitions are rejected with HTTP 422.

## Idempotency Guarantees

Each operation uses operation-scoped idempotency keys and an atomic database flow:

1. **The key is claimed with `INSERT ... ON CONFLICT DO NOTHING`**, which inserts a `PROCESSING` marker row. A duplicate is an ordinary result, not an exception.
2. **Only the request that inserted the marker executes business logic.**
3. On success, the marker row is updated to `COMPLETED` with the resulting `payment_id`, in the same transaction as the business change.
4. Concurrent duplicates block on the unique index until the first transaction finishes. If it committed, they replay the persisted result; if it rolled back, one of them claims the key and executes.
5. Later retries with the same key replay the persisted result, identical to the original response.
6. If business logic fails, the transaction rolls back and the marker with it, so the key can be reused.

This guarantees no duplicate business execution for the same `(operation, idempotency_key)` pair under concurrency. `PaymentConcurrencyTest` verifies it by sending 50 simultaneous requests with one key against a real PostgreSQL and asserting a single execution, identical responses and no server errors.

`IDEMPOTENCY_REQUEST_IN_PROGRESS` (HTTP 409) is retained as a defensive response for a visible `PROCESSING` marker, which the blocking behavior above makes unlikely in practice.

## Events

Every state change publishes an event to Kafka through a **transactional outbox** (design and
trade-offs: [ADR 0001](../../docs/adr/0001-transactional-outbox.md)). The outbox itself, the relay and the
metrics come from the shared [messaging library](../../libs/messaging/README.md); this service opts in with
`outbox.enabled: true` and decides what its events are.

| Event | Emitted when |
|-------|--------------|
| `PaymentCreated` | a payment is created |
| `PaymentAuthorized` | a `CREATED` payment is authorized |
| `PaymentSettled` | an `AUTHORIZED` payment is settled |

Topic `payment.events`, **keyed by `paymentId`** so the events of one payment share a partition
and are consumed in order. Headers: `event-id` and `event-type`. Body (schema version 1):

```json
{
  "eventId": "6c1f0e0a-7d1b-4a39-9a0e-2f4f7c1f5b11",
  "eventType": "PaymentCreated",
  "occurredAt": "2026-10-04T14:09:57.430897Z",
  "paymentId": "da2ea4a0-54ec-4fbf-a565-06fb61ede032",
  "merchantReference": "ORDER-1001",
  "amount": "125.5000",
  "currency": "USD",
  "status": "CREATED"
}
```

Guarantees:

- **Atomic with the state change.** The event is a row written in the same database transaction. If the
  payment does not commit, there is no event; if it commits, the event is durable even if Kafka is down.
- **No events for replays or rejected requests.** Only the request that actually executed emits one.
- **At-least-once.** A crash between the broker's acknowledgement and marking the row published sends the
  event again. Consumers deduplicate on `eventId`.
- **Ordered per payment.** The relay publishes oldest first and stops at the first failed send.

Operating it: `outbox_oldest_pending_age_seconds` is the metric to alert on. Also exposed:
`outbox_events_pending`, `outbox_events_published_total` and `outbox_publish_failures_total`.
Relay settings live under `outbox.*` in `application.yml` (see the library's README); `outbox.relay.enabled=false` turns the
relay off (events then accumulate in the table).

## Error Handling
All API responses include standardized error envelopes with:
- `timestamp` — ISO 8601
- `status` — HTTP status code
- `errorCode` — Machine-readable error identifier
- `message` — Human-readable message
- `details` — Array of additional details

### Error Codes

| Code | Status | Scenario |
|------|--------|----------|
| `VALIDATION_ERROR` | 400 | Invalid input |
| `MISSING_IDEMPOTENCY_KEY` | 400 | Missing header |
| `PAYMENT_NOT_FOUND` | 404 | Payment not found |
| `IDEMPOTENCY_REQUEST_IN_PROGRESS` | 409 | Same key currently processing |
| `IDEMPOTENCY_KEY_CONFLICT` | 409 | Corrupted or inconsistent idempotency record |
| `CONCURRENT_MODIFICATION` | 409 | Optimistic locking conflict |
| `INVALID_PAYMENT_STATE` | 422 | State transition error |
| `INTERNAL_SERVER_ERROR` | 500 | Server error |

## Database Schema

Migrations apply automatically via Flyway on startup.

**Payments Table:**
- `id` (UUID) — Primary key
- `merchant_reference` (VARCHAR 128) — Merchant's order ID
- `amount` (NUMERIC 19,4) — Payment amount
- `currency` (VARCHAR 3) — ISO 4217 currency code
- `status` (VARCHAR 32) — CREATED | AUTHORIZED | SETTLED
- `version` (BIGINT) — Optimistic locking version column
- `created_at`, `updated_at`, `authorized_at`, `settled_at` — Timestamps

**Idempotency Records Table:**
- `id` (BIGSERIAL) — Primary key
- `operation` (VARCHAR 32) — Operation type
- `idempotency_key` (VARCHAR 128) — Client key
- `status` (VARCHAR 16) — PROCESSING | COMPLETED
- `payment_id` (UUID FK, nullable while PROCESSING) — Associated payment
- `updated_at` (TIMESTAMPTZ) — Last status update timestamp
- **Unique constraint:** `(operation, idempotency_key)`

## Testing

### Run All Tests

```bash
./mvnw -pl services/payment-service test
```

Docker must be running: integration tests start a PostgreSQL 16 container with Testcontainers
(no in-memory database; the guarantees depend on PostgreSQL's transaction semantics).

| Suite | Style | What it covers |
|-------|-------|----------------|
| `PaymentConcurrencyTest` | Full HTTP, real PostgreSQL | 50 parallel requests: same-key replay, state-machine races, failed operations release their key, metrics, probes |
| `PaymentServiceTest` | Persistence slice, real PostgreSQL | Create, authorize, settle and error paths |
| `PaymentEventRecordingTest` | Full HTTP, real PostgreSQL | One event per transition and none for replays, parallel duplicates or rejected requests; refuses to write outside a transaction |
| `PaymentEventAtomicityTest` | Full HTTP, real PostgreSQL | When the event cannot be written, neither the payment nor its idempotency key is persisted |
| `PaymentEventDeliveryTest` | Real PostgreSQL and a real Redpanda broker | Events reach Kafka keyed by payment id, in order, with headers, and are never re-sent once acknowledged |

The relay, the repository and the outbox writer have their own tests in the [messaging library](../../libs/messaging/README.md).
| `IdempotencyServiceTest` | Unit (Mockito) | Claim, replay, in-progress and failure paths, metric outcomes |
| `*RepositoryTest` | Persistence slice, real PostgreSQL | Mapping and the unique `(operation, key)` constraint |

## Docker Deployment

The image is built from the repository root because the service inherits the parent POM:

```bash
docker build -f services/payment-service/Dockerfile -t payment-service:latest .
docker compose up --build
```

## CI/CD

GitHub Actions workflows (repository root):
- **Build & Test** — `./mvnw verify` on push/PR to `main`
- **Dependabot** — Dependency updates

## Future Enhancements

- [ ] Authentication & authorization (Spring Security + OAuth 2.0)
- [ ] API rate limiting & throttling
- [ ] Structured logging (SLF4J + ELK)
- [x] Metrics collection (Micrometer + Prometheus)
- [ ] Distributed tracing (OpenTelemetry)
- [ ] OpenAPI/Swagger documentation
- [ ] Load testing (Gatling/JMeter)
- [ ] Data encryption at rest
- [ ] Audit logging
