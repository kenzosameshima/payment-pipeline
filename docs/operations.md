# Operating the pipeline

How to watch the local stack, and what to do about each alert.

## Watching it

```bash
scripts/dev-token.sh --keys     # once
scripts/dev-certs.sh            # once a year
docker compose -f docker-compose.yml -f docker-compose.observability.yml up --build
```

| What | Where |
|------|-------|
| Dashboard (Grafana) | http://localhost:3000 |
| Alerts (Prometheus) | http://localhost:9090/alerts |
| Traces (Jaeger) | http://localhost:16686 |

They need no login and listen on this machine only. Without the second file the stack runs as before, and sends nothing.

Prometheus shows the alerts but tells nobody: there is no Alertmanager, because there is nobody to tell. The rules are in
[alerts.yml](../observability/prometheus/alerts.yml) and work with one.

`metrics-token` renews the token that Prometheus reads the metrics with. It uses the development key, so a real
deployment needs its own way to get a token with the scope `metrics:read`.

## Finding one order

Search Jaeger for the service `order-service` and the operation `http post /api/v1/orders`; one order is one trace. From a
log line, take the first of the two ids in brackets: it is the trace id. From an order's id:

```bash
docker compose exec order-postgres psql -U order_user -d orders \
  -c "SELECT event_type, created_at, published_at, traceparent FROM outbox_events WHERE aggregate_id = '<order id>' ORDER BY id"
```

The second part of `traceparent` is the trace id. Published rows are deleted after 24 hours. See
[ADR 0008](adr/0008-distributed-tracing.md).

To see who or what moved it, and when, ask for its history as an operator:

```bash
curl -H "Authorization: Bearer $(scripts/dev-token.sh olga orders:operate)" localhost:8083/api/v1/orders/<order id>/history
curl -H "Authorization: Bearer $(scripts/dev-token.sh olga payments:operate)" localhost:8080/api/v1/payments/<payment id>/history
```

## Alerts

### OrdersNeedAttention

The saga has given up on an order: a step was not confirmed after the retries, or money has moved that it may not move
back. List them with `GET /api/v1/orders?status=NEEDS_ATTENTION`; `failureReason` says what happened. Fix the cause, then
retry, refund or resolve each one, as described for [operators](../services/order-service/README.md#what-an-operator-can-do). Never change the
database by hand. Afterwards run the [reconciliation](../tools/reconciliation/README.md).

### OrderStepsTimeOut

A service answers late or not at all, and orders are being cancelled for it. The status in the alert names the step:
`AWAITING_PAYMENT` and `AWAITING_SETTLEMENT` wait for the payment service, `AWAITING_STOCK` for the inventory service,
`CANCELLING` for either. Look at the dashboard in this order: is the service up, does an outbox lag behind, does the
provider answer. If everything is up, the load is too high; see [the load test](../tests/load/README.md).

### OutboxStuck

The service cannot publish. Nearly always the broker is away: its log says `Cannot publish outbox event`. Nothing is lost
and orders are still accepted, but they time out until it is back. Then the outbox empties by itself. If only one service
is stuck and its oldest message never leaves, that message is the problem, and those behind it wait for it.

### MessageDeadLettered

A consumer has given up on a message. It is in `<topic>.DLT`, with the exception and the original topic in its headers, and
its effect is missing. Read it in the Redpanda Console (http://localhost:8089), fix the cause, then publish it to its
original topic again with the same key and body. That is safe to repeat: a message that was applied is recognised by its id.
The alert ends after 10 minutes, whether anybody has looked or not.

### MessagesKeepFailing

Attempts fail but nothing is given up on, which is what an unreachable database looks like: its messages are retried until
it is back. Check the service's database. The messages behind the failing one wait.

### ProviderDoesNotAnswer

An operation has had no answer from the payment provider for a minute. It is asked again, at most every 30 seconds, for as
long as it takes, always with the same idempotency key, so the money moves once. Do not retry by hand. The orders
meanwhile time out, and are undone once the provider answers.

### ServiceDown

Prometheus cannot read a service's metrics. If the service is healthy, the token is the problem: look at the log of
`metrics-token`. A service that is really down loses nothing. Its messages wait for it, but the orders do not wait longer
than the saga's timeouts.

### ServerErrors

More than one request in twenty fails with a server error. Filter the traces of that service by `error=true`.

## Changing the alerts

```bash
docker run --rm --entrypoint promtool -v "$PWD/observability/prometheus:/rules" -w /rules prom/prometheus:v3.17.0 \
  test rules alerts-test.yml
```

In Git Bash on Windows, put `MSYS_NO_PATHCONV=1` in front.
