# messaging-support

The messaging building blocks every service shares: a **transactional outbox** to publish messages, a
**processed-message record** for exactly-once effects on top of at-least-once delivery, and **retries with
backoff and dead letters** for consumers. A service adds the dependency and switches on what it uses; Spring
Boot auto-configuration does the wiring. The design and trade-offs are in
[ADR 0001](../../docs/adr/0001-transactional-outbox.md) and
[ADR 0002](../../docs/adr/0002-idempotent-consumers-retries-and-dead-letters.md).

```xml
<dependency>
    <groupId>com.example</groupId>
    <artifactId>messaging-support</artifactId>
    <version>${project.version}</version>
</dependency>
```

## What a service gets

Features that need tables are **opt-in**, so a service never polls a table it does not have.

| Switch | Provides | Needs |
|--------|----------|-------|
| `outbox.enabled=true` | `OutboxWriter`, the relay that publishes to Kafka, the purge, outbox metrics | the `outbox_events` table |
| `messaging.dedup.enabled=true` | `ProcessedMessages` (the claim) and its purge | the `processed_events` table |
| *(always on with Kafka)* | retries with backoff, dead-letter topic, consumer metrics | nothing |

The tables' DDL is in [`messaging/schema.sql`](src/main/resources/messaging/schema.sql). Copy it into the
service's own Flyway migration; the library's tests run against exactly that file, so it cannot drift from the
code.

## Producing: the outbox

```java
@Transactional
public void placeOrder(...) {
    // ... change state ...
    outbox.record(eventId, "inventory.commands", orderId, "ReserveStock", payload);
}
```

- The message is written in **the caller's transaction** (`Propagation.MANDATORY`: calling it outside one fails
  immediately), so it exists if and only if the state change committed. There is no dual write.
- The relay publishes to the **topic stored on each row**, keyed by the row's key. Messages with different keys are sent
  together, and one waits until the broker has the one before it with its key, so messages with one key keep their order.
  A failed send stops the batch, and an advisory lock lets one relay run at a time across instances.
- The message belongs to **the trace it was written in** ([ADR 0008](../../docs/adr/0008-distributed-tracing.md)): the row stores
  it, and the relay sends it on as a `traceparent` header. Written in no trace, as by a timeout, it continues that of the
  last message with its key. For a consumer to continue it, set `spring.kafka.listener.observation-enabled=true`.
- Delivery is **at-least-once**. Put the same `eventId` in the payload so consumers can deduplicate.
- Give the service more than one scheduling thread (`spring.task.scheduling.pool.size`): the relay can wait seconds for
  the broker, and with Spring Boot's default of one thread every other scheduled task waits with it.
- Settings (prefix `outbox`): `batch-size`, `send-timeout`, `retention`, `relay.enabled`,
  `relay.poll-interval`, `purge.interval`. Keep `send-timeout` above the producer's `delivery.timeout.ms`.
- Metrics: `outbox_events_pending`, `outbox_oldest_pending_age_seconds` (alert on this one),
  `outbox_events_published_total`, `outbox_publish_failures_total`.

## Consuming: exactly-once effects

```java
@Transactional
public Outcome handle(Message message) {
    if (!processedMessages.claim(message.id())) {
        return Outcome.DUPLICATE;      // applied before: do nothing
    }
    // ... apply the effect, in this same transaction ...
}
```

- `claim` inserts the message id with `ON CONFLICT DO NOTHING`, in the transaction of the effect
  (`Propagation.MANDATORY`). A duplicate does nothing; a failure after the claim rolls the claim back with the
  effect, so a retry can still apply it.
- Records older than `messaging.dedup.retention` (7 days) are purged. Guard on a business key as well (a unique
  payment id, an order id) so correctness does not depend on the retention.

## Consuming: failures

Registered as the container's error handler, nothing to write:

- A `MalformedMessageException` (extend it or throw it from a parser) can never succeed and is dead-lettered at
  once, without retries.
- While **the database is unavailable** (no connection, shutting down, out of resources, a deadlock), the message is
  retried until it is back, with the same backoff and no limit. Every message would fail the same way, so
  dead-lettering them would only empty the topic into the DLT.
- Anything else is retried with exponential backoff (`messaging.consumer.retry.*`: 5 retries, 0.5 s doubling to
  10 s).
- All retries **block the partition**, which keeps the messages of one key in order.
- When the retries run out, the original message goes to `<topic>.DLT` with the exception in headers, and the
  consumer moves on. If publishing the dead letter fails, the record is redelivered: nothing is dropped.
- An outage shows as `messaging_consumer_attempt_failures_total` rising while nothing is dead-lettered: alert on it.
- Metrics: `messaging_consumer_attempt_failures_total{topic}` and `messaging_consumer_dead_lettered_total{topic}`.

## Tests

| Suite | What it proves |
|-------|----------------|
| `MessagingAutoConfigurationTest` | A service that opts into nothing gets no polling and no table access |
| `OutboxWriterTest` | Written in the caller's transaction, gone on rollback, refused outside a transaction |
| `OutboxTracingTest` | Real database and broker: a message is published in the trace that wrote it, or in that of its key, or without any |
| `OutboxRepositoryTest` | Oldest-first reads, purge, and the relay lock being exclusive across transactions (real PostgreSQL) |
| `OutboxRelayTest` | Lock, different keys sent together, **one key never out of order, also after a failure**, a full batch followed by the next at once |
| `KafkaOutboxPublisherTest` | A broker that cannot be reached is a failed publish, counted and retried, not a crash of the relay run |
| `OutboxRelayKafkaTest` | Real broker: each message reaches its own topic, keyed, in order, with headers, never re-sent |
| `ProcessedMessagesTest` | One claim wins, 20 concurrent claims yield one, rollback releases the claim |
| `DatabaseOutageTest` | Which failures count as the database being unavailable, and which a message can cause by itself |
| `DeadLetterErrorHandlingTest` | Real broker: transient failures are retried, an outage longer than the retries dead-letters nothing, persistent ones dead-lettered after the retries while later messages flow and the offset is committed, malformed ones are not retried |

```bash
./mvnw -pl libs/messaging test    # needs Docker
```
