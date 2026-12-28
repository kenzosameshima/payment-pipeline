# ADR 0008: One trace per order, stored with the work that waits

Status: accepted

Implementation: [libs/observability](../../libs/observability/README.md), used by the outbox in
[libs/messaging](../../libs/messaging/README.md) and by the payment service.

## Context

An order passes through four services, two rounds of messages for every step, and a payment provider. When one takes 40
seconds, the question is where. Logs answer it only after somebody has found the order's lines in four places.

Tracing libraries follow a request as long as it moves from call to call. Here it does not. A message waits in the outbox
until a scheduled job publishes it, a provider call waits in a table until a worker makes it, and a timeout is noticed by
a job that no request started. At each of these places an ordinary trace ends, so one order would leave a dozen fragments.

## Decision

**The trace is a column of the row that waits.** `outbox_events` and `provider_operations` have a `traceparent`, the W3C
text form of a trace and the step to continue. It is written in the transaction that writes the row, and whoever picks the
row up continues from it. Restarts, retries and other instances make no difference, because nothing is kept in memory.

**The relay puts it in a Kafka header.** Consumers continue it as they would from any producer. The message bodies and the
contracts do not change.

**A message written in no trace continues the last one of its key.** That is what a timeout does: the job that finds the
overdue order belongs to no request, but the command it sends belongs to the order. An operator's request has its own
trace, and what it causes stays in that one.

**Polling is not traced.** The relay, the workers, health checks and scrapes run several times a second and mostly find
nothing. The predicates in the library leave them out. Their timers (`tasks_scheduled_execution_seconds`, and
`http_server_requests_seconds` for `/actuator`) go with them.

**One order in ten is recorded, by default.** The decision is made at the first request and travels with the trace, so an
order is recorded everywhere or nowhere. `management.tracing.sampling.probability` changes it. Nothing is sent until
`management.otlp.tracing.endpoint` is set, and the ids are in the logs either way.

**OpenTelemetry through Micrometer.** Spring Boot already measures HTTP and Kafka with Micrometer; the bridge makes the same
observations into spans. The alternative, OpenTelemetry's Java agent, needs no code, but it does not know our tables, so
the trace would still end at each of them.

## Consequences

- Two more columns, empty for older rows. An older instance next to a new one leaves them empty too, and the trace of such
  an order has a gap.
- A retry of a message or a provider call is another step of the same trace, so lost answers can be seen.
- Every write to the outbox outside a trace looks up the last row of its key, through an index.
- A caller can choose its trace id, and ask for its order to be recorded, by sending the header. The ids carry no meaning or
  permission, so the worst it can do is to make its own trace confusing or have more traces stored. A gateway in front of a
  public deployment should drop the header.
- The payment provider receives the header too. It holds random ids and nothing about the customer.
