# Ledger Service

Consumes the payment service's events from Kafka and keeps the settled total per currency. It is
the pipeline's example of an **idempotent consumer**: however many times an event is delivered, and
however often processing fails, each settlement is counted exactly once. The design and trade-offs are
in [ADR 0002](../../docs/adr/0002-idempotent-consumers-retries-and-dead-letters.md).

## What it does

| Event (topic `payment.events`) | Effect |
|--------------------------------|--------|
| `PaymentSettled` | Writes a ledger entry and adds the amount to the currency's balance |
| `PaymentCreated`, `PaymentAuthorized`, anything else | Ignored (no trace, no failure) |

```bash
TOKEN=$(scripts/dev-token.sh auditor ledger:read)      # from the repository root, for the local stack only
curl -H "Authorization: Bearer $TOKEN" localhost:8081/api/v1/ledger/balances
# [{"currency":"USD","total":120.7500,"entries":2},{"currency":"EUR","total":9.0000,"entries":1}]
```

| Request | |
|---|---|
| `GET /api/v1/ledger/balances` | The settled total and the number of payments per currency |
| `GET /api/v1/ledger/entries?after=<paymentId>&limit=<1..500>` | The entries `{"paymentId","amount","currency","recordedAt"}`, ordered by payment id, strictly after the given one; an empty array is the end. `limit` is 500 if left out |
| `GET /api/v1/ledger/balances/check` | Each balance (`total`, `entries`) next to what its entries add up to (`entriesTotal`, `entriesCount`), read in one database snapshot, so the two can be compared while settlements arrive. It adds up all entries |

The last two are for [reconciliation](../../tools/reconciliation/README.md); their amounts are strings.

## Access

Every route above needs a token with the scope `ledger:read`. Without a token the answer is `401`, without the scope
`403`, and the same goes for any route that has no rule. Tokens, their configuration and the rules for health and metrics
are described in the [http-security library](../../libs/http-security/README.md); the reasons are in
[ADR 0004](../../docs/adr/0004-http-authentication.md).

## Guarantees

- **Exactly-once effect.** Each event id is recorded in `processed_events` in the same transaction as the
  entry and the balance increment, using `INSERT ... ON CONFLICT DO NOTHING`. A duplicate does nothing;
  a failure after the claim rolls the claim back so a retry can still apply it.
- **A payment settles once.** `ledger_entries.payment_id` is unique, so a second settlement event with a
  different event id is dropped (`already_settled`).
- **No lost updates.** The balance is changed with an atomic upsert increment, not read-modify-write, so
  concurrent consumers cannot overwrite each other.
- **A database outage is waited out.** Events are retried until the database is back and none is dead-lettered.
- **Bounded retries, then dead letter.** Any other failure is retried 5 times with exponential backoff
  (0.5 s doubling to 8 s). A malformed message is not retried. Both end up on `payment.events.DLT` with
  the original key and body and headers describing the failure, and the consumer moves on.
- **Retries keep order.** They block the partition, so one payment's events are never reordered.

## Operating it

| Metric | Meaning |
|--------|---------|
| `ledger_events_total{outcome}` | `applied`, `duplicate`, `already_settled`, `ignored` |
| `messaging_consumer_attempt_failures_total{topic}` | Failed processing attempts (the first try and each retry), from the messaging library |
| `messaging_consumer_dead_lettered_total{topic}` | Messages sent to the dead-letter topic, from the messaging library |

Alert on `messaging_consumer_dead_lettered_total`: a dead letter needs a person. `duplicate` is normal and harmless.
To reprocess a dead letter after fixing the cause, republish its body to `payment.events` with its original key.

Endpoints: `/actuator/health/liveness` and `/actuator/health/readiness` (public), `/actuator/prometheus` (needs a token with
the scope `metrics:read`).

## Configuration

| Property | Default | Meaning |
|----------|---------|---------|
| `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` or `public-key-location` | none, required | The key tokens are verified with; the service does not start without one |
| `http-security.issuer` | none, required | The only token issuer accepted |
| `ledger.topic` | `payment.events` | Topic to consume; failures go to `<topic>.DLT` |
| `messaging.consumer.retry.max-retries` | `5` | Retries after the first failed attempt |
| `messaging.consumer.retry.initial-interval` / `multiplier` / `max-interval` | `500ms` / `2.0` / `10s` | Backoff schedule |
| `messaging.dedup.enabled` / `retention` | `true` / `7d` | The processed-event record; keep the retention above the topic's retention |
| `spring.kafka.consumer.group-id` | `ledger-service` | Consumer group (offsets are stored under it) |

Retries, dead letters and the dedup record come from the shared [messaging library](../../libs/messaging/README.md).

The service owns its database (`ledger`, port 5433 locally) and never reads the payment service's.

## Running and testing

```bash
docker compose up --build ledger-service     # also starts its database and Redpanda
./mvnw -pl services/ledger-service test      # needs Docker
```

| Suite | What it proves |
|-------|----------------|
| `PaymentEventParserTest` | What is accepted and rejected, including producer fields it does not know yet |
| `LedgerServiceTest` | Real PostgreSQL: duplicate counted once, 20 concurrent deliveries apply once, 30 concurrent settlements lose no update, a failure after the claim releases it, purge |
| `LedgerConsumerKafkaTest` | Real PostgreSQL and Redpanda: applied, duplicate once, retried then applied once, dead-lettered after the retries while later events flow and the offset is committed, malformed dead-lettered without a retry |
| `LedgerAccessTest` | Real PostgreSQL over HTTP: who may read the balances and the metrics, a route without a rule, no start without a key |
| `LedgerExportTest` | Real PostgreSQL over HTTP: the entries in pages, each balance next to its entries, access and refused parameters |
| `LedgerReplayTest` | Rewinds the consumer group to offset 0 so every event is redelivered, and shows nothing changes |
