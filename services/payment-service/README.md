# Payment Processing API

Takes, settles, voids and refunds the payments of orders, by command from the order saga, with an HTTP API for operators: idempotent processing guarantees, optimistic locking and standardized error handling. It is the first service of the [payment-pipeline](../../README.md).

## Quick Start

### Prerequisites

- JDK 21+
- Docker (PostgreSQL for local runs, and for the integration tests via Testcontainers)

The Maven wrapper at the repository root (`./mvnw`) is used for builds; no global Maven is needed.

### Option 1: Docker Compose (Recommended)

From the repository root:

```bash
scripts/dev-token.sh --keys && scripts/dev-certs.sh      # make the local key pair and the broker's certificate, if there are none
docker compose up --build
```

The API starts on `http://localhost:8080` and PostgreSQL is configured automatically.

### Option 2: Local Development

1. **Start PostgreSQL:**
   ```bash
   docker compose up -d postgres
   ```

2. **Run the application** (from the repository root). It does not start without a key and an issuer to verify tokens with, nor
   without a database. The profile `local` has the one started above, and migrates it as its owner:
   ```bash
   scripts/dev-token.sh --keys      # makes the local key pair on first use
   export SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_PUBLICKEYLOCATION=file:../../.dev-keys/public.pem   # the service runs in its module directory
   export HTTPSECURITY_ISSUER=https://payment-pipeline.localhost/dev
   SPRING_PROFILES_ACTIVE=local ./mvnw -pl services/payment-service spring-boot:run
   ```

   Without a broker the API works, but no command arrives and no event leaves. To use the one of the local stack, start it with
   `scripts/dev-certs.sh` and `docker compose up -d redpanda-setup`. Trust its certificate and log in to it as this service, before the
   last command above:
   ```bash
   export SPRING_KAFKA_SECURITY_PROTOCOL=SASL_SSL SPRING_KAFKA_PROPERTIES_SASL_MECHANISM=SCRAM-SHA-256
   export SPRING_KAFKA_SSL_TRUSTSTORETYPE=PEM SPRING_KAFKA_SSL_TRUSTSTORELOCATION=file:../../.dev-certs/ca.pem
   export SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG='org.apache.kafka.common.security.scram.ScramLoginModule required username="payment-service" password="payment_kafka_pass";'
   ```

3. **Verify it's running:**
   ```bash
   curl http://localhost:8080/actuator/health
   ```

### Operational endpoints

| Endpoint | Purpose |
|----------|---------|
| `/actuator/health/liveness`, `/actuator/health/readiness` | Kubernetes-style probes, public |
| `/actuator/prometheus` | Prometheus scrape endpoint; needs a token with the scope `metrics:read` |

Business metrics: `payments_idempotency_total{operation,outcome}` (`executed`, `replayed`,
`in_progress`) and `payments_transitions_total{status}`. Both count only after the transaction
commits, so a failed commit is never reported as success.

## API Usage

**No payment is made over HTTP.** Only the order saga makes them, with an `AuthorizePayment` command (see [Commands](#commands)), so what is
charged is what the order service worked out from its prices, and no caller can choose it. Callers could once make payments here,
for no order; operators can still finish, refund and read those.

Every `POST` requires the `Idempotency-Key` header to ensure idempotent processing, and every request a token:

| Request | Scope |
|---------|-------|
| `POST /api/v1/payments/{id}/authorize` | `payments:operate` |
| `POST /api/v1/payments/{id}/settle` | `payments:operate` |
| `POST /api/v1/payments/{id}/refund` | `payments:operate` |
| `GET /api/v1/payments/{id}/history` | `payments:operate` |
| `GET /api/v1/payments/export` | `payments:operate` or `reconciliation:read` |

Without a valid token the answer is `401`; without the scope, or for a route that has no rule, `403`. A payment made for an order is
moved only by the order's commands: authorizing, settling or refunding it here is refused with `PAYMENT_BELONGS_TO_ORDER`. Tokens and
their configuration are described in the [http-security library](../../libs/http-security/README.md); the reasons are in
[ADR 0004](../../docs/adr/0004-http-authentication.md).

For the local stack, mint a token with the script in the repository root:

```bash
OPERATOR=$(scripts/dev-token.sh olga payments:operate)
```

### Authorize Payment

```bash
curl -X POST http://localhost:8080/api/v1/payments/550e8400-e29b-41d4-a716-446655440000/authorize \
  -H "Authorization: Bearer $OPERATOR" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: unique-key-002" \
  -d '{
    "authorizationCode": "AUTH-20260410-001"
  }'
```

Response:
```json
{
  "paymentId": "550e8400-e29b-41d4-a716-446655440000",
  "merchantReference": "ORDER-1001",
  "amount": 125.5000,
  "currency": "USD",
  "status": "AUTHORIZED",
  "createdAt": "2026-04-10T10:15:30.123456Z",
  "authorizedAt": "2026-04-10T10:16:02.654321Z",
  "settledAt": null,
  "updatedAt": "2026-04-10T10:16:02.654321Z"
}
```

Amounts are always returned at the stored scale (`125.5000`) and timestamps in UTC with
microsecond precision, so a replayed response is identical to the original, byte for byte.

An amount over [the limit of its currency](#authorization-limits), or in a currency without one, is declined: the answer is still
`200`, with `"status": "DECLINED"`, so check the status.

If the payment provider has not answered in time, the response is `202` with the payment still `CREATED` (or, for a
settlement, `AUTHORIZED`; for a refund, `SETTLED`). The service keeps asking; repeat the request with the same key to learn the outcome.

### Settle Payment

```bash
curl -X POST http://localhost:8080/api/v1/payments/550e8400-e29b-41d4-a716-446655440000/settle \
  -H "Authorization: Bearer $OPERATOR" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: unique-key-003" \
  -d '{
    "settlementReference": "SET-20260410-001"
  }'
```

### Refund Payment

```bash
curl -X POST http://localhost:8080/api/v1/payments/550e8400-e29b-41d4-a716-446655440000/refund \
  -H "Authorization: Bearer $OPERATOR" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: unique-key-004" \
  -d '{
    "reason": "The customer sent it back"
  }'
```

Gives the whole amount back; there are no partial refunds. The `reason` is required, at most 500 characters, and is kept
with the token's subject in `payment_refund_requests`. A payment that is not `SETTLED`, or whose refund was already asked
for, answers `409` with `PAYMENT_NOT_REFUNDABLE`. If the provider refuses, the answer is `422` with `PAYMENT_REFUSED`, the
payment stays `SETTLED`, and the provider is not asked again.

### Export Payments

`GET /api/v1/payments/export?after=<id>&limit=<1..500>` lists every payment, ordered by id, strictly after the given one; an
empty array is the end. `limit` is 500 if left out. It is what [reconciliation](../../tools/reconciliation/README.md) reads.

```json
[{"id":"550e8400-e29b-41d4-a716-446655440000","orderId":null,"status":"CREATED","amount":"125.5000","currency":"USD","updatedAt":"2026-04-10T10:15:30.123456Z"}]
```

The amount is a string, and `orderId` is null for a payment that was made over HTTP. `updatedAt` is when the payment **or what was
asked of the provider about it** last changed, so it can be later than the `updatedAt` of the other responses: while the
provider is being asked, the payment is not at rest, even if its status is old.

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
│   │   ├── service/          # Business logic, the payment state machine, idempotency, mappers
│   │   ├── commands/         # Commands from the order service: parser, idempotent handler, Kafka listener
│   │   ├── events/           # Payment event types and the recording of events in the outbox
│   │   ├── repository/       # JPA repositories
│   │   ├── domain/           # Entities, enums
│   │   └── config/           # Spring configuration
│   └── resources/
│       └── db/migration/     # Flyway SQL migrations
└── test/
    └── java/com/example/payments/
        ├── api/              # HTTP-level concurrency tests
        ├── commands/         # Command parsing, handling and Kafka end-to-end tests
        ├── events/           # Event recording, atomicity and Kafka delivery tests
        ├── service/          # Unit and persistence tests for services
        └── repository/       # Integration tests for repositories
```

## Payment State Machine

```
CREATED --authorize--> AUTHORIZED --settle--> SETTLED --refund--> REFUNDED
   |                       |
   +--decline--> DECLINED  +--void--> VOIDED     (void is also allowed from CREATED)
```

**Creating and voiding happen only through commands** (below). The HTTP API authorizes (or declines, over the limit), settles and refunds payments without an order. Invalid
transitions are rejected with HTTP 422 over HTTP (409 for a refund), and with a rejection event over Kafka. The transitions live in
`PaymentLifecycle`, which both paths share, and `PaymentLifecycleTest` pins down every allowed and every refused one.

## The Payment Provider

Authorizing, settling, voiding and refunding ask an external payment provider (`payments.provider.base-url`; in development,
[provider-simulator](../provider-simulator/README.md)). The request is committed to `provider_operations` first, the call is made with no
transaction open, and the answer is applied in another transaction. Without an answer the provider is asked again, with the
same idempotency key, until it answers, so a lost answer neither loses a payment nor takes it twice. An amount over
the limit of its currency is declined without asking. See [ADR 0005](../../docs/adr/0005-payment-provider.md).

One instance makes up to `payments.provider.max-concurrent-calls` (32) calls at a time from its worker, and a call without an
answer does not hold up the others. How long the provider takes to answer decides how many operations a second that is.

Metrics: `payments_provider_calls_total{kind,outcome}` (`approved`, `refused`, `no_answer`) and
`payments_provider_oldest_pending_seconds`, the one to alert on: operations are never given up, so one that is never
answered only shows up as age.

### Authorization limits

`payments.authorization-limits` has the largest amount that can be authorized in each currency:

| USD | BRL | EUR | GBP | JPY | KWD |
|-----|-----|-----|-----|-----|-----|
| 10000.00 | 50000.00 | 8000.00 | 7000.00 | 1000000 | 3000.000 |

**A currency without a limit is not accepted.** Its payments are declined, whatever the amount, and the order is rejected like for
any other decline, with the reason. To accept another currency, or change a limit, set it, for example with the environment variable
`PAYMENTS_AUTHORIZATIONLIMITS_CHF=8000.00`; `0` stops accepting one of those above. The service does not start without any limit, with a
code that is not a currency, or with an amount that is negative or not possible in its currency (`1000.5` JPY).

## History

`GET /api/v1/payments/{id}/history` (`payments:operate`) lists every status a payment has had, oldest first: `statusBefore`, `statusAfter`, `cause`,
`causeId`, `actor`, `reason` and `changedAt`.

| `cause` | `causeId` | `actor` |
|---------|-----------|---------|
| `HTTP` | | The caller who created it, when that could be done over HTTP |
| The type of a command, such as `AUTHORIZE_PAYMENT` | The command's id | |
| `PROVIDER_ANSWER` | The operation's id, which is also the idempotency key at the provider | Whoever asked for the operation over HTTP; nobody for a command |

- **The database writes it**, with a trigger, so no change of a status can go without a row, not even one made by hand. That one has the
  cause `DATABASE` and the database user as its actor.
- **Rows are only ever added.** The database refuses to change or delete them, and the same goes for the refund requests.
- It begins with the version that introduced it. A payment from before has no earlier rows.

## Idempotency Guarantees

Each operation uses idempotency keys scoped to the caller and the operation, and an atomic database flow:

1. **The key is claimed with `INSERT ... ON CONFLICT DO NOTHING`**, which inserts a `PROCESSING` marker row. A duplicate is an ordinary result, not an exception.
2. **Only the request that inserted the marker executes business logic.**
3. On success, the marker row is updated to `COMPLETED` with the resulting `payment_id`, in the same transaction as the business change.
4. Concurrent duplicates block on the unique index until the first transaction finishes. If it committed, they replay the persisted result; if it rolled back, one of them claims the key and executes.
5. Later retries with the same key replay the persisted result, identical to the original response.
6. If business logic fails, the transaction rolls back and the marker with it, so the key can be reused.
7. **A key names one request.** The marker stores a SHA-256 fingerprint of what the key was first used for (the payment id
   for authorize and settle; the payment id and the reason for a refund). The same key with a different
   request is refused with HTTP 409 `IDEMPOTENCY_KEY_REUSED` and nothing is executed, instead of being answered with the
   first request's result as if the new one had run.
8. **A key belongs to its caller**, the token's `sub`. Two callers can use the same key; neither sees the other's result.
   Keys recorded before they belonged to a caller are refused for everybody, also with `IDEMPOTENCY_KEY_REUSED`: such a
   request might be a late retry, so it is not run again, and might be somebody else's, so it is not answered.

This guarantees no duplicate business execution for the same `(caller, operation, idempotency_key)` under concurrency. `PaymentConcurrencyTest` verifies it by sending 50 simultaneous requests with one key against a real PostgreSQL and asserting a single execution, identical responses and no server errors.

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
| `PaymentDeclined` | a `CREATED` payment is refused at authorization; the body has a `reason` |
| `PaymentVoided` | a `CREATED` or `AUTHORIZED` payment is cancelled |
| `PaymentSettlementRejected` | a settle command found the payment not `AUTHORIZED`; the state is unchanged and `reason` says why |
| `PaymentVoidRejected` | a void command found the payment already `SETTLED` or `REFUNDED`; the state is unchanged and `reason` says why |
| `PaymentRefunded` | a `SETTLED` payment is refunded, always in full |
| `PaymentRefundRejected` | a refund command found the payment not `SETTLED`, or the provider refused the refund; the state is unchanged and `reason` says why |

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

A payment made for an order also has an `orderId`, which only commands can set. **It is what links a payment to an order;
never use `merchantReference` for that**: in payments that were made over HTTP it is whatever the caller wrote. `PaymentVoided` for an order that
never had a payment has the `orderId` (also its key) and a `reason`, but no `paymentId`, `amount`, `currency` or
`merchantReference`.

The optional `reason` field appears only on the events that need one (a decline or a rejection) and is left out
of the others, so those are unchanged. Consumers ignore fields they do not know.

Guarantees:

- **Atomic with the state change.** The event is a row written in the same database transaction. If the
  payment does not commit, there is no event; if it commits, the event is durable even if Kafka is down.
- **No events for replays or rejected requests.** Only the request that actually executed emits one.
- **At-least-once.** A crash between the broker's acknowledgement and marking the row published sends the
  event again. Consumers deduplicate on `eventId`.
- **Ordered per payment.** The relay sends an event only after the broker has the one before it of the same payment.

Operating it: `outbox_oldest_pending_age_seconds` is the metric to alert on. Also exposed:
`outbox_events_pending`, `outbox_events_published_total` and `outbox_publish_failures_total`.
Relay settings live under `outbox.*` in `application.yml` (see the library's README); `outbox.relay.enabled=false` turns the
relay off (events then accumulate in the table).

## Commands

The payment service is the payment step of the order saga. It consumes commands from the order service on
`payment.commands`, **keyed by `orderId`** so the commands of one order are applied in the order they were sent.
Every command carries a `commandId`; the payment it concerns is found by its `order_id`, which is unique.

| Command | Does | If it cannot |
|---------|------|--------------|
| `AuthorizePayment` (`orderId`, `amount`, `currency`) | Creates the payment and asks the provider to authorize it, or declines it if the amount exceeds [the limit of its currency](#authorization-limits), or the currency has none | A payment for the order already exists, or the order was voided before it had one: nothing changes |
| `SettlePayment` (`orderId`) | Asks the provider to settle an `AUTHORIZED` payment | Already `SETTLED`: nothing changes, and `PaymentSettled` is sent again. Any other state: `PaymentSettlementRejected` |
| `VoidPayment` (`orderId`) | Voids a `CREATED` or `AUTHORIZED` payment, at the provider too if it may know of it | Already `VOIDED` or `DECLINED`: nothing changes, and `PaymentVoided` is sent again (with a `reason` for a declined payment). No payment: the order is remembered as voided and `PaymentVoided` is sent, with a `reason`. `SETTLED` or `REFUNDED`: `PaymentVoidRejected` |
| `RefundPayment` (`orderId`) | Asks the provider to give back the whole amount of a `SETTLED` payment | Already `REFUNDED`: nothing changes, and `PaymentRefunded` is sent again. Any other state, also while the settlement has no answer yet: `PaymentRefundRejected` |

- **Exactly-once effect.** The command id is claimed in the transaction that applies it, so a redelivered command does
  nothing, 20 concurrent deliveries apply it once, and a failure after the claim releases it for the retry.
- **Answered when the provider answers.** The event that answers a command follows the provider's decision. A command
  repeated in the meantime adds nothing, and is answered by the same event. A refused settlement is a
  `PaymentSettlementRejected`, and a refused refund a `PaymentRefundRejected`; asking again gets the same refusal.
- **Idempotent by state, and retried commands always answer.** A command for a state the payment is already in
  changes nothing. A settle, void or refund, which the sender retries when it has not heard back, is acknowledged again, so a
  sender that missed the first answer (or got it in a state that no longer wanted it) converges instead of waiting for
  ever. The extra acknowledgement is harmless: a sender ignores an answer it no longer needs. Authorizing is not
  retried, so a repeated authorization for an order is simply ignored.
- **The sender hears every outcome.** When a command cannot be applied, the state stays as it is and a rejection
  event says why, otherwise the saga would wait for ever. A settle or refund for an order with no payment is the exception: it is logged and counted
  (`payments_commands_total{outcome="PAYMENT_NOT_FOUND"}`); commands of one order are applied in order, so it means the sender is wrong.
- **Malformed commands are not guessed at.** A message that is not JSON, lacks a field, has an amount the column
  would round, or names an unknown command type goes straight to `payment.commands.DLT` with the failure in headers.
  An unknown type is an error here, unlike an unknown event type for a consumer, because dropping it would leave the
  sender's saga waiting.

Body (schema version 1; unknown fields are ignored):

```
json
{
  "commandId": "3f1d5a9e-6c0b-4b8e-9d57-6a1c2f0e8b44",
  "commandType": "AuthorizePayment",
  "orderId": "7b1c6e2a-9d3f-4e55-8f0a-1c2d3e4f5a6b",
  "amount": "125.5000",
  "currency": "USD"
}
```

Metrics: `payments_commands_total{outcome}` (`REQUESTED`, `IN_PROGRESS`, `DECLINED`, `VOIDED`, `REJECTED`,
`ALREADY_DONE`, `DUPLICATE`, `PAYMENT_NOT_FOUND`), plus the library's `messaging_consumer_*` counters for retries and dead letters.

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
| `MALFORMED_REQUEST` | 400 | Body missing or not valid JSON |
| `INVALID_PARAMETER` | 400 | A path or query parameter has the wrong format (for example a payment id that is not a UUID) |
| `MISSING_IDEMPOTENCY_KEY` | 400 | Missing header |
| `PAYMENT_NOT_FOUND` | 404 | Payment not found |
| `REQUEST_REJECTED` | 401, 403, 415 | Refused before it reached the API: no valid token; no scope for it, or no such route or method; media type not supported |
| `IDEMPOTENCY_REQUEST_IN_PROGRESS` | 409 | Same key currently processing |
| `IDEMPOTENCY_KEY_REUSED` | 409 | The key was already used for a different request, or before keys belonged to a caller |
| `IDEMPOTENCY_KEY_CONFLICT` | 409 | Corrupted or inconsistent idempotency record |
| `PAYMENT_REFUSED` | 422 | The payment provider refused the settlement or the refund; the payment is unchanged |
| `PAYMENT_NOT_REFUNDABLE` | 409 | The payment is not `SETTLED`, or its refund was already asked for |
| `PAYMENT_BELONGS_TO_ORDER` | 409 | The payment was made for an order, which authorizes, settles and refunds it |
| `CONCURRENT_MODIFICATION` | 409 | Optimistic locking conflict |
| `INVALID_PAYMENT_STATE` | 422 | State transition error |
| `INTERNAL_SERVER_ERROR` | 500 | Server error; `details` is always empty, the cause is only in the service log |

## Database Schema

Migrations apply automatically via Flyway on startup.

**Payments Table:**
- `id` (UUID) — Primary key
- `merchant_reference` (VARCHAR 128) — Merchant's order ID
- `order_id` (UUID, unique, nullable) — The order the payment was made for; null for payments that were made over HTTP
- `owner` (VARCHAR 255, nullable) — The subject that made it over HTTP; null for an order's payment and for payments older than this column. The service no longer reads or writes it
- `amount` (NUMERIC 19,4) — Payment amount
- `currency` (VARCHAR 3) — ISO 4217 currency code
- `status` (VARCHAR 32) — CREATED | AUTHORIZED | SETTLED | DECLINED | VOIDED | REFUNDED
- `version` (BIGINT) — Optimistic locking version column
- `created_at`, `updated_at`, `authorized_at`, `settled_at`, `voided_at`, `refunded_at` — Timestamps

**Idempotency Records Table:**
- `id` (BIGSERIAL) — Primary key
- `caller` (VARCHAR 255, nullable) — The subject whose key it is; null for keys older than this column
- `operation` (VARCHAR 32) — Operation type
- `idempotency_key` (VARCHAR 128) — Client key
- `request_fingerprint` (VARCHAR 64, nullable) — SHA-256 of the request the key was first used for
- `status` (VARCHAR 16) — PROCESSING | COMPLETED
- `payment_id` (UUID FK, nullable while PROCESSING) — Associated payment
- `updated_at` (TIMESTAMPTZ) — Last status update timestamp
- **Unique constraint:** `(caller, operation, idempotency_key)`

**Provider Operations Table:** what was asked of the payment provider: `payment_id` and `kind` (AUTHORIZE, CAPTURE, VOID, REFUND;
unique together), `status` (PENDING, APPROVED, REFUSED, CANCELLED), `attempts`, `next_attempt_at`, the provider's
reference or its reason for refusing. The `id` is the idempotency key of every attempt.

**Payment Refund Requests Table:** who asked for each refund and why: `payment_id` (primary key: a payment is refunded once),
`requested_by` (the token's subject, or the id of the command for an order's payment), `reason` (null for a command, which
carries none) and `requested_at`. Written with the operation to ask the provider for, and never changed.

**Payment Status Changes Table:** every status of every payment, written by a trigger and never changed; see [History](#history).

**Voided Orders Table:** `order_id` (UUID, primary key) and `voided_at`. Orders voided before they had a payment.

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
| `PaymentHistoryTest` | Full context, real PostgreSQL: every status with its cause and who asked for it, a change made by hand, rows that cannot be changed or deleted |
| `ProviderFailureTest` | Full context, real PostgreSQL, the provider simulator over HTTP | A lost answer, a process that dies after the call, a provider that is down, refusals, voids and refunds that cross an unanswered call, concurrent refunds, concurrent workers, a call without an answer that holds up nobody, the limit on open calls |
| `PaymentServiceTest` | Full context, real PostgreSQL | Authorize, settle and error paths |
| `PaymentLifecycleTest` | Persistence slice, real PostgreSQL | Every allowed transition of the state machine and every refused one, with the event each records |
| `PaymentPropertiesTest` | Configuration only | The shipped authorization limits, changing and adding one with an environment variable, and no start with limits that cannot be right |
| `PaymentCommandParserTest` | Unit | What is accepted and rejected, including an unknown command type, an amount the column would round, and fields a later sender adds |
| `PaymentCommandHandlerTest` | Full context, real PostgreSQL | Authorize, decline over the limit of each currency and in a currency without one, settle, void, refund, every rejection, redelivery, a different command for the same order, 20 concurrent deliveries, and a failure after the claim releasing the command |
| `PaymentCommandConsumerTest` | Real PostgreSQL and a real Redpanda broker | Commands in, events out: authorize then settle, void, decline with its reason, a redelivered command producing no more events, and malformed or unknown commands dead-lettered while later ones still run |
| `PaymentEventRecordingTest` | Full HTTP, real PostgreSQL | One event per transition and none for replays, parallel duplicates or rejected requests; refuses to write outside a transaction |
| `PaymentEventAtomicityTest` | Full context, real PostgreSQL | When the event cannot be written, the payment is not persisted either, and the command can be delivered again |
| `PaymentEventDeliveryTest` | Real PostgreSQL and a real Redpanda broker | Events reach Kafka keyed by payment id, in order, with headers, and are never re-sent once acknowledged |
| `IdempotencyServiceTest` | Unit (Mockito) | Claim, replay, in-progress and failure paths, a key reused for a different request, metric outcomes |
| `IdempotencyKeyReuseTest` | Full HTTP, real PostgreSQL | A retry replays; the same key with a different authorize, settle or refund is refused with 409 and runs nothing, and so is a key recorded before keys belonged to a caller |
| `ApiErrorHandlingTest` | Full HTTP, real PostgreSQL | Malformed JSON, a bad payment id, a verb without a rule or a wrong media type answer 4xx, not 500; 500s and lock conflicts reveal nothing of the cause |
| `PaymentRulesTest` | Full HTTP, real PostgreSQL | The authorization limit, a payment without an order never standing in for an order's, an order's payment refused over HTTP, and which payments can be refunded and what is kept of it |
| `PaymentAccessTest` | Full HTTP, real PostgreSQL | Tokens that are missing or cannot be trusted, **nobody making a payment over HTTP**, only operators moving one, a route without a rule, one key used by two callers, no start without a key |
| `CallerMigrationTest` | Real PostgreSQL | The migration keeps older payments and keys and gives them to nobody, and makes keys unique per caller |
| `OrderIdMigrationTest` | Real PostgreSQL | The migration links existing payments to orders only if they were made by command |
| `*RepositoryTest` | Persistence slice, real PostgreSQL | Mapping and the unique `(caller, operation, key)` constraint |

The relay, the repository and the outbox writer have their own tests in the [messaging library](../../libs/messaging/README.md).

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

- [x] Authentication & authorization (Spring Security + OAuth 2.0)
- [ ] API rate limiting & throttling
- [ ] Structured logging (SLF4J + ELK)
- [x] Metrics collection (Micrometer + Prometheus)
- [x] Distributed tracing (OpenTelemetry)
- [ ] OpenAPI/Swagger documentation
- [x] Load testing (k6)
- [ ] Data encryption at rest
- [ ] Audit logging
