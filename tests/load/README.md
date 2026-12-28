# Load test

Places orders at a steady rate and measures what a customer notices: how long the answer takes, and how long the order
takes to be confirmed. Written for [k6](https://k6.io), which runs in a container.

## Running it

Start the stack with its dashboard ([Operating the pipeline](../../docs/operations.md)), then, from the repository root:

```bash
docker run --rm --network payment-pipeline_default -v "$PWD/tests/load:/load:ro" \
  -e RATE=40 -e DURATION=30s \
  -e OPERATOR_TOKEN="$(scripts/dev-token.sh load-operator stock:operate prices:operate)" \
  -e CUSTOMER_TOKEN="$(scripts/dev-token.sh load-customer orders:write orders:read)" \
  grafana/k6:2.4.0 run /load/orders.js
```

In Git Bash on Windows, put `MSYS_NO_PATHCONV=1` in front of `docker`. The network is named after the project, which is the
folder's name unless you chose another.

| Setting | Default | Meaning |
|---------|---------|---------|
| `RATE` | `20` | Orders a second. They are placed at this rate however slow the answers are |
| `DURATION` | `60s` | How long orders are placed. The run then waits for the last ones |
| `FOLLOW_ONE_IN` | `10` | One order in this many is followed until it is confirmed |

The run fails if more than 1% of the requests fail, if the answer takes more than 500 ms or the confirmation more than 5 s
(p95), or if any followed order is not confirmed. The tokens last 15 minutes.

It places real orders in the local databases. `docker compose down -v` removes them with everything else in there.

## What it found

All on one laptop with 16 threads, 30 s at each rate from 40 up and shorter below. The simulator answers in milliseconds,
so these numbers compare versions; they do not predict a real deployment.

| Orders a second | Confirmed after (p95), before | after the fix | Not confirmed, before | after the fix |
|---|---|---|---|---|
| 10 | 3.1 s | 2.3 s | none | none |
| 40 | **35.8 s** | **3.9 s** | 5 of 120 followed | none |
| 80 | not measured | 26.4 s | not measured | none |
| 120 | not measured | 45.8 s | not measured | 28 of 360 followed |

### The bottleneck: the provider worker

At 40 orders a second the API still answered within 52 ms (p95) and no message waited longer than a second, but orders
took over half a minute and some were cancelled, although nothing had failed. The dashboard showed where they were: the
oldest unanswered provider operation was 20 s old.

The payment service's worker took 8 operations, called the provider for all of them at once, waited until every call had
ended, and slept for 200 ms. That is at most 40 operations a second, and an order needs two. It was also worse than slow: one
call without an answer held up every other payment until its timeout.

Now a run starts calls and does not wait for them. A new one starts as soon as another has ended, up to 32 at a time
(`payments.provider.max-concurrent-calls`). At the same load the oldest operation was 0.2 s old.

### The next one: the outbox relay

From 80 orders a second messages wait in the outbox, up to 7 s in the order service. The relay sends one message, waits until
the broker has it on disk, and only then sends the next, because a later message must not overtake an earlier one. That
order is only needed among messages with the same key, so messages with different keys could be sent together.

Below that load most of the 2 to 3 seconds is waiting for polls: a relay looks every 500 ms, and an order passes one six
times.
