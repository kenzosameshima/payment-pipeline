# observability

What the services share about tracing: **one trace per order**, although most of its work waits in a table for a while. A
service adds the dependency; Spring Boot auto-configuration does the wiring. The design and trade-offs are in
[ADR 0008](../../docs/adr/0008-distributed-tracing.md).

A service that uses [messaging-support](../messaging/README.md) has it already.

## Carrying a trace over a table

HTTP requests and Kafka messages carry their trace in a header by themselves. A row that a scheduled job picks up later does
not, so store the trace with it and continue from there:

```java
// in the request: a nullable VARCHAR(55) column
row.traceparent = traces.current();

// in the job
traces.resume(row.traceparent, "provider capture", Span.Kind.CLIENT, () -> call(row));
```

- `current()` is null outside a trace, and `resume` then just does the work.
- Steps are nested, so what the work writes or sends continues the trace.
- An exception marks the step as failed and is passed on.
- The outbox does this for messages. Use it for other tables of pending work.

`Traces.NONE` is for tests that build an object by hand.

## What is not traced

Scheduled jobs, requests to `/actuator/` and Spring Security's own steps. They are also not measured as observations.

## Configuration

These are Spring Boot's own properties.

| Property | Default | Meaning |
|----------|---------|---------|
| `management.otlp.tracing.endpoint` | none | Where to send traces, for example `http://jaeger:4318/v1/traces`. Without it none are sent |
| `management.tracing.sampling.probability` | `0.1` | The share of new traces that is recorded |
| `spring.kafka.listener.observation-enabled` | `false` | Must be `true` for a consumer to continue the trace of a message; the services set it |

The trace id is in every log line of a request or message, whether it is recorded or not.

## Tests

| Suite | What it proves |
|-------|----------------|
| `TracesTest` | With real tracing: what is stored, that resumed work is a step of the stored trace, that an unrecorded trace stays so, failures, unusable values, and that health checks and polling leave nothing |
| `TraceExportTest` | A finished step really reaches the configured endpoint, over HTTP |

```bash
./mvnw -pl libs/observability test    # does not need Docker
```
