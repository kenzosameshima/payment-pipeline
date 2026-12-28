# Ledger Service

Consumes the payment service's events from Kafka and keeps the books: an immutable **double-entry journal**, and the
total per currency. It is the pipeline's example of an **idempotent consumer**: however many times an event is delivered,
and however often processing fails, each settlement and refund is counted exactly once. The design and trade-offs are in
[ADR 0002](../../docs/adr/0002-idempotent-consumers-retries-and-dead-letters.md) (the consumer) and
[ADR 0007](../../docs/adr/0007-double-entry-ledger.md) (the journal).

## What it does

| Event (topic `payment.events`) | Effect |
|--------------------------------|--------|
| `PaymentSettled` | Writes a journal entry with its two postings and adds the amount to the currency's balance |
| `PaymentRefunded` | Writes an entry of its own that gives the amount back, and subtracts it from the balance. The settlement stays as it is |
| `PaymentCreated`, `PaymentAuthorized`, anything else | Ignored (no trace, no failure) |

```bash
TOKEN=$(scripts/dev-token.sh auditor ledger:read)      # from the repository root, for the local stack only
curl -H "Authorization: Bearer $TOKEN" localhost:8081/api/v1/ledger/balances
# [{"currency":"USD","total":120.7500,"entries":2},{"currency":"EUR","total":9.0000,"entries":1}]
```

| Request | |
|---|---|
| `GET /api/v1/ledger/balances` | What the provider owes us and the number of journal entries per currency: the settled total less what was refunded, and the number of settlements and refunds |
| `GET /api/v1/ledger/entries?after=<paymentId>&limit=<1..500>` | The settled payments `{"paymentId","amount","currency","refundedAmount","recordedAt"}`, ordered by payment id, strictly after the given one; an empty array is the end. `refundedAmount` is `0.0000` if nothing was given back, and `recordedAt` is the time of the latest change. `limit` is 500 if left out |
| `GET /api/v1/ledger/balances/check` | Each balance (`total`, `entries`) next to what the journal adds up to (`entriesTotal`, `entriesCount`), read in one database snapshot, so the two can be compared while settlements arrive. It adds up the whole journal |
| `GET /api/v1/ledger/accounts` | The balance of every account per currency, `{"currency","account","balance"}`, added up from all postings. Debits are positive and credits negative, so each currency adds up to zero. An account without postings is not listed |

The last three are for audits, `entries` and `balances/check` for [reconciliation](../../tools/reconciliation/README.md) in
particular; their amounts are strings.

## The journal

An entry (`journal_entries`) is one fact about one payment. Its postings (`journal_postings`) move the amount between accounts
and add up to zero. A debit is positive, a credit negative.

| Account | Meaning | Settlement | Refund |
|---------|---------|------------|--------|
| `PROVIDER_RECEIVABLE` | What the payment provider owes us. This is the `total` in `/balances` | `+amount` | `-amount` |
| `SALES` | What was sold | `-amount` | |
| `REFUNDS` | What was given back, apart from the sales so that both stay visible | | `+amount` |

The database refuses, whoever asks: an entry that does not add up to zero or has no postings, and any `UPDATE`, `DELETE` or
`TRUNCATE` of the two tables. A mistake is corrected by another entry.

## Access

Every route above needs a token with the scope `ledger:read`. Without a token the answer is `401`, without the scope
`403`, and the same goes for any route that has no rule. Tokens, their configuration and the rules for health and metrics
are described in the [http-security library](../../libs/http-security/README.md); the reasons are in
[ADR 0004](../../docs/adr/0004-http-authentication.md).

## Guarantees

- **Exactly-once effect.** Each event id is recorded in `processed_events` in the same transaction as the
  entry and the balance increment, using `INSERT ... ON CONFLICT DO NOTHING`. A duplicate does nothing;
  a failure after the claim rolls the claim back so a retry can still apply it.
- **A payment settles once and is refunded once.** `journal_entries` is unique per payment and kind, so a second settlement
  or refund event with a different event id is dropped (`already_settled`, `already_refunded`).
- **A refund is recorded even if its settlement is missing**, which happens when the settlement was dead-lettered. The totals
  are right again once that one is republished; until then reconciliation reports the payment.
- **The books always balance.** All postings of a currency add up to zero, and what is written is never changed.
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
| `ledger_events_total{outcome}` | `applied`, `duplicate`, `already_settled`, `already_refunded`, `ignored` |
| `messaging_consumer_attempt_failures_total{topic}` | Failed processing attempts (the first try and each retry), from the messaging library |
| `messaging_consumer_dead_lettered_total{topic}` | Messages sent to the dead-letter topic, from the messaging library |

Alert on `messaging_consumer_dead_lettered_total`: a dead letter needs a person. `duplicate` is normal and harmless.
To reprocess a dead letter after fixing the cause, republish its body to `payment.events` with its original key.

Endpoints: `/actuator/health/liveness` and `/actuator/health/readiness` (public), `/actuator/prometheus` (needs a token with
the scope `metrics:read`).

### Deploying the version that records refunds

Deploy it before the first refund is made. An older version ignores `PaymentRefunded` without a trace, and the consumer group
has then moved past it; reconciliation reports such a payment as `REFUND_NOT_IN_LEDGER`.

### Deploying the version with the journal

Migration V3 turns the settled payments into journal entries and drops the table they were in.

1. Run the [reconciliation](../../tools/reconciliation/README.md). If it reports `LEDGER_BALANCE_MISMATCH`, V3 will fail too.
2. **Stop every instance of the older version**, then take a backup. An old instance cannot run beside the new schema: it would
   dead-letter every settlement. The events wait in Kafka meanwhile.
3. Start the new version. If the converted entries do not add up to the balances, it logs which currencies differ, rolls back
   and does not start; the old tables are as they were, and the old version can be started again.

To correct such a difference, find out first which side is wrong. If it is the balance, rebuild it, with no instance
running, and start the new version again:

```sql
BEGIN;
DELETE FROM balances;
INSERT INTO balances SELECT currency, sum(amount), count(*) FROM ledger_entries GROUP BY currency;
COMMIT;
```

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
| `JournalIntegrityTest` | Real PostgreSQL: entries that do not balance or have no postings are refused, and so is every change to what is written |
| `JournalMigrationTest` | A V2 database with data: nothing changes or gets lost, books that disagree are refused and left alone, a settlement being written is waited for |
| `LedgerServiceTest` | Real PostgreSQL: duplicate counted once, 20 concurrent deliveries apply once, 30 concurrent settlements lose no update, a refund is counted once and also without its settlement, a failure after the claim releases it, purge. After every test the books balance |
| `LedgerConsumerKafkaTest` | Real PostgreSQL and Redpanda: applied, duplicate once, retried then applied once, dead-lettered after the retries while later events flow and the offset is committed, malformed dead-lettered without a retry |
| `LedgerAccessTest` | Real PostgreSQL over HTTP: who may read the balances and the metrics, a route without a rule, no start without a key |
| `LedgerExportTest` | Real PostgreSQL over HTTP: the entries in pages, each balance next to its entries, the accounts, what was refunded, access and refused parameters |
| `LedgerReplayTest` | Rewinds the consumer group to offset 0 so every event is redelivered, and shows nothing changes |
