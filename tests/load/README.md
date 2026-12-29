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

### The next one: the outbox relay, and one partition behind it

From 80 orders a second messages waited in the outbox. The relay sent one message, waited until the broker had it on disk, and
only then sent the next, although that order is only needed among messages with the same key. Now messages with different
keys are sent together, and a full batch is followed by the next at once instead of after the poll interval.

That alone moved the queue. Every topic had one partition, so the order service handled one event at a time, and an order
causes three: at 80 orders a second its backlog grew to 1,098 messages. Now the topics have 6 partitions, and the services
handle several at a time (`spring.kafka.listener.concurrency`).

Measured at 80 orders a second for 20 s, after a warm-up, without the dashboard and tracing, the versions in turn:

| | Before | | After | |
|---|---|---|---|---|
| Round | 1 | 2 | 1 | 2 |
| Confirmed after (p95) | 24.2 s | 26.1 s | 13.8 s | 3.9 s |
| Waited in the outbox (p95) | 5.8 s | 7.8 s | 0.6 s | 0.5 s |

**These numbers do not compare with the table above.** The laptop was short of memory and doing other work, which is why the
two rounds after the change differ so much. What holds is that both are faster than both before it. The limits at higher
rates have not been measured.

### What security and the histories cost

Server-side prices, the status histories, the restricted database users and the broker's login came before the relay was made
faster. Each version was measured twice at 40 orders a second for 20 s, on the same laptop with little else running, in
the order A, B, C, C, B, A:

| Version | Confirmed after (p95) |
|---|---|
| A: before them (`e1c8cfd`) | 6.5 s, 5.7 s |
| B: with them (`2fac39c`) | 44.7 s, 11.4 s |
| C: with the faster relay, 6 partitions and TLS to the broker (`b26de61`) | 2.6 s, 3.1 s |

They made each message a little more work, and with one message handled at a time that was enough for queues to form at this
rate. How much is not certain: in the first round of B the API was slow as well, so something else was in the way. With
messages handled side by side, all of it together is faster than the version without it.

Below that load most of the 2 to 3 seconds is waiting for polls: a relay looks every 500 ms, and an order passes one six
times.
