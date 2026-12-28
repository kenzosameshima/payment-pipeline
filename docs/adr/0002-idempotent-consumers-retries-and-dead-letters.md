# ADR 0002: Idempotent consumers, bounded retries and a dead-letter topic

Status: accepted

## Context

The payment service publishes events at least once (ADR 0001), and Kafka redelivers a record after a
consumer crash, a rebalance, or an offset reset. A consumer therefore sees the same event more than
once, and sometimes cannot process an event at all. The ledger service makes both visible: it adds
each settled payment to a per-currency balance, so applying an event twice overstates the balance.

## Decision

**Deduplicate in the same transaction as the effect.** The ledger records every event id it has
applied in `processed_events`, inserted with `ON CONFLICT DO NOTHING`, in the same database
transaction that writes the ledger entry and increments the balance. The insert is the claim:

- If it inserts, this delivery applies the event.
- If it conflicts, the event was applied before and the delivery does nothing. A duplicate arriving
  concurrently waits on the unique index until the first transaction finishes, then does nothing.
- If anything fails after the claim, the claim rolls back with the effect, so a retry can still apply
  the event. An event is never marked done without its effect, nor applied without being marked.

**A second guard on the business key.** `journal_entries` is unique per payment and kind, so a payment settles
once even if a buggy producer emitted two settlement events with different event ids. This is also
why purging old dedup records is safe (below).

**Commit the offset after the transaction.** The listener uses ack mode `RECORD`: an offset is
committed only after its record was handled. A crash in between redelivers the record, and the dedup
absorbs it. The effect is exactly-once; the delivery stays at-least-once.

**Wait out a database outage.** While the database is unavailable (no connection, shutting down, out of
resources, a deadlock), the message is retried until it is back, with the backoff below but no limit. The
message is not at fault and the next one would fail the same way, so giving up would move every message
that arrives during the outage to the dead-letter topic and leave the ledger incomplete until someone
replayed them. A query timeout does not count: one message can cause that by itself, every time.

**Retry other failures with exponential backoff, in place.** Any other failure that is not a malformed
message is retried 5 times, waiting 0.5 s, 1 s, 2 s, 4 s and 8 s (about 15 s in total), then
dead-lettered. The retries block the partition. That is deliberate: events are keyed by payment id,
so blocking keeps one payment's events in order, and a failing event is never overtaken by the next.

**Dead-letter what cannot succeed.** A message that is not valid JSON, or lacks a field the ledger
needs, can never be processed, so it skips the retries and goes straight to `<topic>.DLT`. So does an
event whose retries ran out. The dead letter carries the original key and body unchanged, plus
headers with the original topic, partition and offset, and the exception with its stack trace. The
consumer then commits the offset and moves on, so one bad message cannot stall the topic. If
publishing the dead letter fails, the record is redelivered and handled again: nothing is dropped
silently.

**Tolerate evolution.** Unknown fields are ignored, and only the fields the ledger uses are required,
and only for the events it acts on. The producer can add fields, and add event types, without
breaking this consumer.

**Bound the dedup table.** Records older than 7 days (configurable, and to be kept above the topic's
retention) are purged. Redelivering an event older than that cannot double count, because the unique
payment id still rejects it.

## Consequences

- **Head-of-line blocking.** While one event is being retried, the partition waits, up to about 15
  seconds per failing event, or for as long as the database is down. With several failing events in a row a backlog builds. If this becomes a
  problem, retry topics (non-blocking retries) trade the ordering guarantee for throughput; the
  dedup does not change.
- **The dead-letter topic needs an owner.** Nothing reads it. Alert on
  `messaging_consumer_dead_lettered_total` and `messaging_consumer_attempt_failures_total`. After a
  fix, republish the dead letter's body to the main topic with its original key: the event never reached the ledger, so the
  dedup lets it through exactly once.
- **Exactly-once is an effect, not a delivery guarantee.** Kafka's own exactly-once semantics cover
  Kafka-to-Kafka pipelines; they cannot make a write to PostgreSQL and an offset commit atomic.
  Idempotent application is the practical way to get the same result here.
- **Every consumer repeats this pattern.** It was extracted into the shared messaging library in
  milestone 4, when the order, inventory and payment services needed it too (the rule of three). The
  library keeps the pieces that are the same everywhere (the claim, the retries, the dead letters) and
  leaves the business key guard and the effect to each service.

## How it is verified

Against a real PostgreSQL and a real Redpanda broker: 30 concurrent deliveries of one event apply it
once; concurrent settlements add up without losing an update; a failure after the claim releases it; a
transient failure is retried and applied once; a persistent failure is dead-lettered after exactly the
configured attempts while the next event still goes through, and its offset is committed; a malformed
message is dead-lettered without a retry; and rewinding the consumer group to the start of the topic,
so every event is delivered again, leaves balances, entries and the dedup table unchanged.
