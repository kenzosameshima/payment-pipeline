# ADR 0001: Publish payment events through a transactional outbox

Status: accepted

Implementation: the shared [messaging library](../../libs/messaging/README.md), used by every service that publishes.
The outbox row names its own topic, so one service can publish to several.

## Context

When a payment changes state, other services must hear about it. That means two writes: the new
state goes to PostgreSQL and an event goes to Kafka. They cannot be made atomic with a single
transaction, and whichever order we pick fails in one of two ways:

| Approach | Failure |
|----------|---------|
| Commit, then publish | A crash between the two loses the event: the payment is settled and nobody is told. |
| Publish, then commit | The commit can fail or roll back after the event is out: consumers act on a change that never happened. |
| Publish inside the transaction | Same as above, and the transaction now holds a connection while it waits on the broker. |

## Decision

Write the event to an `outbox_events` table **in the same transaction** as the state change. A
separate relay reads unpublished rows and publishes them to Kafka. The state change and the
decision to emit an event now commit atomically, because they are one commit.

- **Atomic write.** `OutboxService.record` uses `Propagation.MANDATORY`: it joins the business
  transaction and fails loudly if there is none, so the dual write cannot be reintroduced by
  accident.
- **Replays emit nothing.** The event is written by the idempotent handler, which only the request
  that claimed the idempotency key executes (see the service README).
- **Delivery is at-least-once.** The relay marks a row published only after the broker has
  acknowledged it. A crash after the acknowledgement but before the mark is committed publishes the
  event again. Every event carries a stable `eventId` (payload and `event-id` header) so consumers
  can deduplicate; that is milestone 3.
- **Ordering per payment.** Messages are keyed by `paymentId`, so one payment's events share a
  partition. The relay sends events with different keys together, but one with the same key only after the
  broker has acknowledged the one before it, and **stops at the first failure**, so no event
  overtakes another of its payment. A transaction-scoped PostgreSQL advisory lock allows one active
  relay across all instances, which keeps that guarantee when the service is scaled out.
- **Payload stored as `TEXT`, forwarded verbatim.** The relay never queries inside it, so `jsonb`
  would add a conversion step and no capability. Money is a string in the payload.
- **Bounded waits.** The relay holds a database transaction (and the lock) while it calls the broker.
  Batch size, the producer's `max.block.ms`, `request.timeout.ms` and `delivery.timeout.ms` bound that
  time, and `outbox.send-timeout` is kept above `delivery.timeout.ms` so the relay never abandons a
  send that is still in flight and then retries it (which would be a duplicate of our own making).
- **Retention.** Published rows are purged after 24 hours so the table stays small.

## Consequences

- **Latency.** Events leave within one poll interval (500 ms by default), not instantly.
- **Throughput does not scale with instances.** One relay publishes at a time. That is the price of
  simple ordering. Within a batch only events with the same key wait for each other, and a full batch is
  followed by the next at once; the metrics below show when that stops being enough.
- **Duplicates are possible.** Consumers must be idempotent. This is a deliberate choice over
  exactly-once delivery, which would need distributed transactions across PostgreSQL and Kafka.
- **The broker can be down without affecting payments.** Events accumulate in the outbox and drain
  when it returns. Payments keep working, which is the reason to decouple at all.
- **The number of partitions is the limit for consumers.** One partition is handled one message at a time.
  [`kafka/setup.sh`](../../kafka/setup.sh) creates the topics with 6; `spring.kafka.listener.concurrency` says how many of them
  an instance handles at once.

## Operating it

- `outbox_oldest_pending_age_seconds`: the metric to alert on. A few events stuck for an hour is an
  outage; a large count that drains in a second is not.
- `outbox_events_pending`, `outbox_events_published_total`, `outbox_publish_failures_total`.

## Alternatives considered

- **Change data capture (Debezium) on the outbox table.** Removes polling latency and the relay's
  transaction-while-calling-the-broker, at the cost of Kafka Connect and Debezium to run and
  monitor. A reasonable next step if latency or throughput demand it; the table design does not
  change.
- **Kafka transactions with a two-phase commit across PostgreSQL and Kafka.** Not supported in a
  way that makes this simpler or safer than at-least-once plus idempotent consumers.
- **`LISTEN/NOTIFY` to wake the relay.** Would cut latency without CDC, but notifications are lost
  when no one is listening, so polling would still be needed as the source of truth.
