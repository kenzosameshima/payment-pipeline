# Architecture and trade-offs

How `payment-pipeline` is put together, what happens to an order when things go right and when they do not, and what each
design decision costs. The decisions themselves are recorded in the [ADRs](adr); this page connects them.

- [Overview](#overview)
- [System architecture](#system-architecture)
- [An order that succeeds](#an-order-that-succeeds)
- [Failure, compensation and operator recovery](#failure-compensation-and-operator-recovery)
- [A lost provider response](#a-lost-provider-response)
- [Core design trade-offs](#core-design-trade-offs)
- [Performance and bottleneck case study](#performance-and-bottleneck-case-study)
- [Reading order](#reading-order)

## Overview

Placing an order means holding the customer's money, holding the stock and then taking the money. The three steps happen in two
services with a database each, and at a payment provider that takes part in nobody's transaction. Any message can arrive twice, any
process can die between two steps, and the provider can take the money and never say so. No single transaction covers all of that.

The pipeline makes the separate records agree in the end, and makes it visible when they cannot. What it guarantees:

| Guarantee | How | Decision |
|-----------|-----|----------|
| A state change and its message exist together or not at all | Transactional outbox | [ADR 0001](adr/0001-transactional-outbox.md) |
| A message delivered many times has its effect once | The message id is claimed in the transaction of the effect | [ADR 0002](adr/0002-idempotent-consumers-retries-and-dead-letters.md) |
| An order is finished, undone, or handed to a person; it does not hang silently | Orchestrated saga with deadlines in the database | [ADR 0003](adr/0003-order-saga.md) |
| Only a verified caller with the right scope gets in, and sees only its own orders | Each service verifies the token itself and denies by default | [ADR 0004](adr/0004-http-authentication.md) |
| A lost answer from the provider neither loses a payment nor takes it twice | The intent is committed first, and every attempt has the same idempotency key | [ADR 0005](adr/0005-payment-provider.md) |
| A disagreement between the systems is found | Reconciliation from outside | [ADR 0006](adr/0006-reconciliation.md) |
| The books balance, and what is written stays | Double-entry journal guarded by the database | [ADR 0007](adr/0007-double-entry-ledger.md) |

What it does not guarantee matters as much. An order is not confirmed when the request returns: `POST /api/v1/orders` answers `202`
and the client polls. Between two steps the systems disagree for a while, and a reader can see that. And some cases need a person.

## System architecture

```mermaid
flowchart LR
    customer["Customer"]
    operator["Operator"]

    subgraph api["Services: each one verifies the JWT itself, there is no gateway"]
        orders["order-service (8083): prices, orders, saga"]
        payments["payment-service (8080): payments, provider worker"]
        inventory["inventory-service (8082): stock, reservations"]
        ledger["ledger-service (8081): double-entry journal"]
    end

    provider["provider-simulator (8090): stands in for the payment provider"]

    subgraph broker["Redpanda: SASL_SSL, SCRAM-SHA-256, one user and ACLs per service"]
        paymentCommands["payment.commands (6 partitions)"]
        paymentEvents["payment.events (6 partitions)"]
        inventoryCommands["inventory.commands (6 partitions)"]
        inventoryEvents["inventory.events (6 partitions)"]
        deadLetters["A .DLT topic for each of the four (1 partition each)"]
    end

    subgraph databases["PostgreSQL: one server per service"]
        ordersDb[("orders (5435)")]
        paymentsDb[("payments (5432)")]
        inventoryDb[("inventory (5434)")]
        ledgerDb[("ledger (5433)")]
    end

    migrations["Flyway: one step per database, as its owner, before the service starts"]
    reconciliation["tools/reconciliation: reads and compares, never repairs"]

    subgraph overlay["Observability overlay: docker-compose.observability.yml"]
        metricsToken["metrics-token: renews the scrape token"]
        prometheus["Prometheus (9090)"]
        grafana["Grafana (3000)"]
        jaeger["Jaeger (16686)"]
    end

    customer -->|"Bearer JWT"| orders
    operator -->|"Bearer JWT"| api

    orders -->|"writes"| paymentCommands
    orders -->|"writes"| inventoryCommands
    paymentCommands --> payments
    inventoryCommands --> inventory
    payments -->|"writes"| paymentEvents
    inventory -->|"writes"| inventoryEvents
    paymentEvents --> orders
    paymentEvents --> ledger
    inventoryEvents --> orders
    api -.->|"messages given up on"| deadLetters

    payments -->|"Bearer API key, Idempotency-Key"| provider

    orders -->|"order_app"| ordersDb
    payments -->|"payments_app"| paymentsDb
    inventory -->|"inventory_app"| inventoryDb
    ledger -->|"ledger_app"| ledgerDb
    migrations -->|"schema and grants"| databases

    reconciliation -.->|"export API"| orders
    reconciliation -.->|"export API"| payments
    reconciliation -.->|"entries, balance check"| ledger
    reconciliation -.->|"payments held, Bearer API key"| provider

    metricsToken -->|"token file"| prometheus
    prometheus -->|"scrapes metrics"| api
    api -.->|"OTLP traces"| jaeger
    grafana --> prometheus
    grafana --> jaeger
```

- **Commands go one way, events come back.** The order service is the only one that writes commands. The ledger only listens. No
  service calls another over HTTP, and none reads another's database.
- **Order in a topic is order per key.** Commands and inventory events are keyed by order id, payment events by payment id. One key
  stays in one partition, so a compensation cannot overtake the step it undoes.
- **The owner of a database is not its user.** Flyway migrates as the owner (`order_user`, `payments_user`, `inventory_user`,
  `ledger_user`) and ends. The service logs in as the restricted `*_app` user, whose rights
  [`database/afterMigrate.sql`](../database/afterMigrate.sql) works out again after every migration.
- **The provider knows who is asking.** The payment service and the reconciliation send it an API key as a Bearer token. It is not
  one of the JWTs above, and those are never sent to the provider.
- **Topics, broker users and ACLs are made once by a step of their own**, [`kafka/setup.sh`](../kafka/setup.sh). Topics do not make
  themselves, so a misspelt name is an error.
- **The observability overlay is optional.** Without it the stack runs the same and sends no traces.

## An order that succeeds

Every message below is written to the sender's outbox in the transaction that decided to send it, and published by a relay that looks
every 500 ms. Every receiver claims the message id in the transaction that applies it.

```mermaid
sequenceDiagram
    autonumber
    actor C as Customer
    participant O as order-service
    participant K as Redpanda
    participant P as payment-service
    participant V as Payment provider
    participant I as inventory-service
    participant L as ledger-service

    C->>O: POST /api/v1/orders with Idempotency-Key
    Note over O: Verify the token, look up the prices, work out the amount
    Note over O: One transaction: order, items, AuthorizePayment in the outbox
    O-->>C: 202 Accepted, AWAITING_PAYMENT

    O->>K: AuthorizePayment
    K->>P: AuthorizePayment
    Note over P: 1. Intent: payment CREATED and a provider operation, committed
    P->>V: 2. Call: authorize, with no transaction open
    V-->>P: APPROVED, the amount is held
    Note over P: 3. Answer: AUTHORIZED and the event, committed
    P->>K: PaymentAuthorized
    K->>O: PaymentAuthorized
    Note over O: The amount and currency match, AWAITING_STOCK

    O->>K: ReserveStock
    K->>I: ReserveStock
    Note over I: Lock every SKU, reserve all items or none
    I->>K: StockReserved
    K->>O: StockReserved
    Note over O: AWAITING_SETTLEMENT, the point of no return

    O->>K: SettlePayment
    K->>P: SettlePayment
    Note over P: Intent committed
    P->>V: Capture, with no transaction open
    V-->>P: APPROVED, the money is taken
    Note over P: SETTLED and the event, committed
    P->>K: PaymentSettled

    par The saga
        K->>O: PaymentSettled
        Note over O: CONFIRMED
    and The books
        K->>L: PaymentSettled
        Note over L: SETTLEMENT entry: PROVIDER_RECEIVABLE +amount, SALES -amount
    end

    C->>O: GET /api/v1/orders/{id}
    O-->>C: CONFIRMED
```

- **The price is the server's.** The amount comes from the `prices` table. A client may send the total it was shown; if the order
  costs anything else, the answer is `409` and nothing is ordered.
- **The same key gives the same order.** Idempotency keys belong to the caller, and the same key with a different request is refused.
- **Easy to undo comes first.** The authorization and the reservation are holds. Everything that can fail comes before the capture.
- **The ledger is not a step of the saga.** It hears of the settlement by itself, so `CONFIRMED` can be visible shortly before the entry
  is, or after it.

## Failure, compensation and operator recovery

The broker and the outboxes are left out here to keep the picture readable; commands and events travel as above. The order service
gives each step 30 s by default, and 20 s in the local stack.

```mermaid
sequenceDiagram
    autonumber
    actor Op as Operator
    participant O as order-service
    participant P as payment-service
    participant V as Payment provider
    participant I as inventory-service
    participant L as ledger-service

    alt The card is declined
        O->>P: AuthorizePayment
        P->>V: Authorize
        V-->>P: REFUSED
        P-->>O: PaymentDeclined with the reason
        Note over O: REJECTED, there is nothing to undo
    else The stock is short
        Note over O,P: The payment is AUTHORIZED
        O->>I: ReserveStock
        I-->>O: StockReservationFailed, nothing is held
        Note over O: CANCELLING
        O->>P: VoidPayment
        P->>V: Void
        V-->>P: APPROVED, the hold is released
        P-->>O: PaymentVoided
        Note over O: CANCELLED
    else The settlement is not answered
        Note over O,I: The payment is AUTHORIZED and the stock is reserved
        loop First attempt and 3 retries, each after a timeout
            O->>P: SettlePayment with a new command id
        end
        P-xV: Capture, asked again with the same key until it is answered
        Note over O: NEEDS_ATTENTION, not undone: the money may have been taken
        opt The answer comes late
            P-->>O: PaymentSettled
            Note over O: CONFIRMED
        end
    end

    Note over Op,L: What an operator can do with an order in NEEDS_ATTENTION

    alt Retry
        Op->>O: POST /api/v1/orders/{id}/retry with a note
        O->>P: SettlePayment again, or the compensations that are pending
        Note over O: An answer finishes the order, silence brings it back
    else Resolve as CONFIRMED
        Op->>O: POST /api/v1/orders/{id}/resolve, status CONFIRMED
        Note over O: CONFIRMED, refused while a compensation is pending
    else Resolve as CANCELLED, nobody knows whether the money was taken
        Op->>O: POST /api/v1/orders/{id}/resolve, status CANCELLED
        Note over O: CANCELLING, not closed yet
        O->>P: VoidPayment
        O->>I: ReleaseStock
        I-->>O: StockReleased
        Note over P: The void waits until the capture is answered
        alt The money was not taken
            P->>V: Void
            V-->>P: APPROVED
            P-->>O: PaymentVoided
            Note over O: CANCELLED
        else The money was taken
            P-->>L: PaymentSettled
            Note over L: SETTLEMENT entry
            P-->>O: PaymentVoidRejected, the payment is SETTLED
            Note over O: NEEDS_ATTENTION, only a refund helps now
        end
    end

    opt Refund a CONFIRMED order, or one whose money is known to be taken
        Op->>O: POST /api/v1/orders/{id}/refund with a note
        Note over O: CANCELLING
        O->>P: RefundPayment
        O->>I: ReleaseStock
        P->>V: Refund, always the whole amount
        V-->>P: APPROVED, the money is given back
        P-->>O: PaymentRefunded
        P-->>L: PaymentRefunded
        Note over L: REFUND entry: PROVIDER_RECEIVABLE -amount, REFUNDS +amount
        I-->>O: StockReleased
        Note over O: CANCELLED, once both are confirmed
    end
```

- **What a timeout means depends on the step.** An unanswered authorization or reservation is undone, because a hold is safe to undo
  even if it never happened. An unanswered capture is asked for again, because undoing it blindly could cancel an order that was paid.
- **Compensations always answer**, also when there was nothing to undo. An unanswered one is sent again up to 3 times, and then the order
  needs a person too.
- **An order over the limit of its currency, or in a currency without one, is declined** without asking the provider, and is rejected
  like any other decline.
- **A refund does not change the settlement.** The ledger gets a second entry, so what was sold and what was given back both stay
  visible.
- **What operators do is on record.** Who, what and why is written to `order_interventions` in the same transaction.

All the cases, including a refund that is refused, are in
[ADR 0003](adr/0003-order-saga.md) and in [what an operator can do](../services/order-service/README.md#what-an-operator-can-do).

## A lost provider response

The worst answer from a provider is none. Here it takes the money and the response never arrives.

```mermaid
sequenceDiagram
    autonumber
    participant K as Redpanda
    participant H as Command handler
    participant D as payments database
    participant W as Provider worker
    participant V as Payment provider
    participant L as ledger-service

    K->>H: SettlePayment
    H->>D: Claim the command id, add the CAPTURE operation as PENDING
    Note over D: Committed: the intent survives any crash from here on

    W->>D: Claim the operation: attempt 1, lease of 15 s
    Note over W,D: Committed: no transaction or row lock is open during the call
    W->>V: POST /v1/captures, Idempotency-Key is the operation id
    Note over V: Captures the money and saves the answer under the key
    V--xW: The response is lost

    alt The worker sees the connection drop or the call time out
        W->>D: No answer is not a refusal: ask again after 0.5 s, doubling up to 30 s
    else The process died during the call
        Note over D: Nobody reports back, the lease runs out after 15 s
    end

    W->>D: Claim the operation: attempt 2, by this instance or another
    W->>V: POST /v1/captures with the same Idempotency-Key
    Note over V: Known key: does nothing and repeats the saved answer
    V-->>W: APPROVED

    W->>D: Lock the payment, complete the operation if it is still PENDING
    Note over D: One transaction: operation APPROVED, payment SETTLED, PaymentSettled in the outbox
    D->>K: The relay publishes PaymentSettled
    K->>L: PaymentSettled, perhaps more than once
    Note over L: Claims the event id: one SETTLEMENT entry
    Note over V,L: One capture, one settled payment, one entry
```

Two mechanisms lead to the second attempt. A worker that is alive notices that there was no answer and schedules the next try. The
lease is for the worker that is not: it is longer than one call can take, so a second worker does not normally start while the first is still
calling. If it happens anyway, the key at the provider and the check that the operation is still `PENDING` keep the result the same.

Four guards keep one capture from being counted twice, each against a different kind of repetition:

| Repetition | Guard |
|------------|-------|
| The broker delivers a command or event again | The message id in `processed_events` |
| The saga sends a new `SettlePayment` for the same order | `provider_operations` has one row per payment and kind |
| The worker calls the provider again | The operation's id is the idempotency key |
| A different event settles the same payment again | `journal_entries` is unique per payment and kind |

[`ServiceCrashIT`](../tests/system/README.md#what-is-broken-and-why-the-state-stays-consistent) kills the payment service in exactly this
state and expects every order to end `CONFIRMED` with one capture.

## Core design trade-offs

### 1. Orchestrated saga, not choreography or two-phase commit

**Chosen:** the order service owns a state machine, sends commands and receives events ([ADR 0003](adr/0003-order-saga.md)).

| | Orchestrated saga | Choreography | Two-phase commit |
|---|---|---|---|
| Where the flow is | In one class, with one status per order | Spread over the services that react | In the coordinator |
| Who notices a stuck order | The saga, by its deadline | Nobody in particular | The participants, which hold locks while they wait |
| A participant is down | Orders wait, then are cancelled | Orders wait | Nothing commits |
| Between the steps | Each step is visible at once | Each step is visible at once | Locks are held until the outcome is known |
| Works with PostgreSQL, Kafka and an HTTP provider | Yes | Yes | No |

**What it costs.** Compensations have to be written, retried and tested, and they can fail too. There is no isolation, so stock can be
held for an order that will be cancelled. The participants' behaviour is part of the saga's correctness: a command has to be idempotent
by state and answer every outcome. And the order service has to know every step.

**When it would be different.** Two-phase commit is not a stricter option here but an impossible one, since the provider and the broker
cannot join the transaction. A workflow engine such as Temporal or Camunda becomes the better tool when there are many sagas; for one, a
state machine and a timeout scan are small enough to own.

### 2. At-least-once delivery with an outbox and idempotent consumers, not Kafka EOS or CDC

**Chosen:** the message is a row written with the state change, a polling relay publishes it, and the consumer deduplicates in the
transaction of the effect ([ADR 0001](adr/0001-transactional-outbox.md),
[ADR 0002](adr/0002-idempotent-consumers-retries-and-dead-letters.md)).

- **Kafka's exactly-once semantics** cover pipelines from Kafka to Kafka. They cannot make a write to PostgreSQL and an offset commit
  one step, and that is where the effects are here. So delivery is at-least-once, and the *effect* is exactly-once.
- **Change data capture with Debezium** would remove the polling and the relay's open transaction, at the cost of running and watching
  Kafka Connect and Debezium. The table would stay as it is, so it remains a possible next step.

**What it costs.** Each hop waits for a poll of up to 500 ms, and an order passes a relay six times. One relay per service publishes at a
time, held by an advisory lock, so more instances do not publish faster. The relay keeps a database transaction open while it
waits for the broker, which is why its batch and the producer's timeouts are bounded. Retries block their partition: that keeps one key in
order, and one failing message delays those behind it by up to about 15 s, or for as long as the database is down. A
message that still fails goes to the `.DLT`, which needs a person.

### 3. Immutable double-entry ledger, not a mutable balance

**Chosen:** a settlement or refund is an entry whose postings add up to zero, and the database refuses anything else
([ADR 0007](adr/0007-double-entry-ledger.md)).

A table with only a balance answers how much there is, and not why. A refund would overwrite the evidence, and a wrong update would look
like a right one. In the journal a wrong posting rule shows by itself, because its postings do not add up to zero and the entry cannot commit. Any
other mistake is corrected by another entry, and both stay visible. The rules are in the database, as a deferred constraint trigger and triggers that refuse `UPDATE`, `DELETE` and `TRUNCATE`,
so they also hold for a script or a person at a prompt.

There is still a running total in `balances`. It is a cached figure, changed in the transaction of the entry, and
`GET /api/v1/ledger/balances/check` compares it with the journal in one snapshot.

**What it costs.** Three rows for each settlement instead of one, and a check for each at the commit. A new account takes a
migration, and a fourth one needs a new rule against adding postings to an old entry. The triggers do not stop the tables' owner, who
can turn them off; the restricted user of [ADR 0009](adr/0009-least-privilege.md) is what keeps the service itself from doing so.

### 4. Provider calls outside the transaction, not inside it, and repeating, not polling

**Chosen:** commit the intent, call with nothing open, commit the answer ([ADR 0005](adr/0005-payment-provider.md)).

- **Calling inside the transaction** is the simplest code. But a rollback after the call forgets money that moved, and a slow provider
  uses up the connection pool.
- **Asking the provider for the state** after a lost answer is needed when a provider has no idempotency keys. With them, repeating the
  request is the same question with a simpler answer. Only the reconciliation asks for the state.

**What it costs.** One operation takes three transactions, and a worker has to be run and watched. It relies on the provider honouring
the key. There is no limit to the retries: an operation that is never answered stays pending for ever, on purpose, so
`payments_provider_oldest_pending_seconds` has to be alerted on. An operator's HTTP request may get a `202` instead of a result.

### 5. Reconciliation from outside with a grace period, not joins or continuous checks

**Chosen:** a separate program reads the services' export APIs and the provider, and only calls something a disagreement if every
record in it has been at rest for 5 minutes ([ADR 0006](adr/0006-reconciliation.md)).

- **Joining the databases** would tie the tool to four schemas, and the provider has none to read. The records would still not be from
  one instant.
- **Checking continuously from the events** finds problems sooner, but trusts the events, and a lost event is one of the things to find.

It shares no code with the services, so it does not repeat their mistakes. It never repairs, because which side is right depends on the
cause and a repair can move money. A run that could not read everything ends with exit code 2 and no report.

**What it costs.** A real problem in a fresh record is reported one grace period late. The rule needs clocks that agree to within that period. Every
run reads everything into memory, which suits this pipeline and not a large one. Stock is not compared.

### 6. Security in depth, not at one gate

**Chosen:** every layer checks for itself, so that a hole in one does not open the next ([ADR 0004](adr/0004-http-authentication.md),
[ADR 0009](adr/0009-least-privilege.md)).

| Layer | What is enforced |
|-------|------------------|
| HTTP | Each service is a JWT resource server that checks signature, issuer, audience and expiry locally. A route that is not in its `AccessRules` is denied |
| Ownership | An order and an idempotency key belong to the token's subject. Somebody else's order answers `404`, like one that does not exist |
| Money | The amount comes from the server's prices. No route makes a payment; only the saga's command does, and each currency has its limit |
| Database | A service's user reads, adds and changes rows and owns nothing. It cannot change a table or turn off a trigger. It can `DELETE` only from `outbox_events` and `processed_events`, whose expired rows it purges. On `orders` and `payments` it has `UPDATE` only on the columns that change, so not on the owner, the amount, the currency or which order a payment is for |
| Evidence | The journal, prices, order items, interventions, refund requests and stock changes can only be added to. The status histories of orders and payments are written by a trigger, and the service can only read them |
| Broker | TLS, a SCRAM login per service, and ACLs: only the order service can command, and only the payment service can say that money moved |

**What it costs.** A token cannot be revoked before it expires. An unknown path answers `403` and not `404`, and a new endpoint does not
work until it has a rule. A migration has to work with the version that is still running, because it runs before the service is
replaced. And a compromised service can still change the rows it has to change, though not without a line in the history.

**What is for development only, stated plainly:**

- The passwords and the provider's default API key are in `docker-compose.yml`, which is why every port it opens on the host is bound
  to `127.0.0.1` only. Tokens are signed with a key made by `scripts/dev-token.sh`. A deployment needs a secret store and an identity
  provider.
- Only the broker's traffic is encrypted. The HTTP APIs, the calls to the simulator and the database connections are not.
- The Redpanda Console and the observability pages ask for no login, and are protected only by being bound to `127.0.0.1` too. The console can write to every topic.
- `metrics-token` can read the private development key.
- The broker is a single node, its certificate lasts a year, and the provider simulator moves no money and forgets everything when it restarts.
- A service started by itself, outside the compose stack, has no default database and does not migrate. To run Flyway and
  log in as the owner, with the development passwords, it has to be given the Spring profile `local` (`SPRING_PROFILES_ACTIVE=local`).

### 7. A trace stored with the work that waits, not only in headers

**Chosen:** `outbox_events` and `provider_operations` have a `traceparent` column, written with the row
([ADR 0008](adr/0008-distributed-tracing.md)).

Ordinary tracing follows a request from call to call. Here the work waits in a table until a scheduled job picks it up, and the trace
would end there, leaving one order in a dozen fragments. With the column, whoever picks up the row continues its trace, also after a
restart or on another instance. A command sent by a timeout continues the last trace of its order. The OpenTelemetry Java agent
would need no code, but it does not know these tables.

**What it costs.** A column in two kinds of tables, and a lookup of the key's last message for each one written outside a trace. A caller can
choose its trace id by sending the header, so a gateway in front of a public deployment should drop it. One order in ten is
recorded by default (all of them with the overlay), so the trace of a particular order may not be there; its id is in the logs either way.

## Performance and bottleneck case study

The numbers are from [the load test](../tests/load/README.md), which places orders with k6 at a steady rate, however slow the answers
are, and follows one in ten until it is confirmed.

**Read them as comparisons.** Everything ran on one laptop with 16 threads, and the simulator answers in milliseconds, so they do not
predict a real deployment. The three measurements were made under different conditions, so compare versions within a table and
not numbers between tables.

### The provider worker

30 s at 40 orders a second and above, and shorter below:

| Orders a second | Confirmed after (p95), before | After the fix | Not confirmed, before | After the fix |
|---|---|---|---|---|
| 10 | 3.1 s | 2.3 s | none | none |
| 40 | **35.8 s** | **3.9 s** | 5 of 120 followed | none |
| 80 | not measured | 26.4 s | not measured | none |
| 120 | not measured | 45.8 s | not measured | 28 of 360 followed |

At 40 orders a second the API still answered within 52 ms (p95) and no message waited longer than a second, yet orders took over half a
minute and some were cancelled. Nothing had failed. The dashboard showed where they were: the oldest unanswered provider operation was
20 s old.

The worker took 8 operations, called the provider for all of them, waited until the last had ended, and slept for 200 ms. That is at most
40 operations a second, and an order needs two. One call without an answer also held up every other payment until its timeout. Now a
new call starts as soon as another has ended, up to 32 at a time (`payments.provider.max-concurrent-calls`), and at the same load the
oldest operation was 0.2 s old.

### The outbox relay, and one partition behind it

From 80 orders a second messages waited in the outbox. The relay sent one, waited for the broker, and only then sent the next, although
that order matters only for messages with the same key. Sending different keys together moved the queue instead of removing it: every
topic had one partition, the order service handled one event at a time, and its backlog grew to 1,098 messages. So the topics got
6 partitions, and the services handle several at a time.

80 orders a second for 20 s, after a warm-up, without the dashboard and tracing, the versions in turn:

| | Before, round 1 | Before, round 2 | After, round 1 | After, round 2 |
|---|---|---|---|---|
| Confirmed after (p95) | 24.2 s | 26.1 s | 13.8 s | 3.9 s |
| Waited in the outbox (p95) | 5.8 s | 7.8 s | 0.6 s | 0.5 s |

The laptop was short of memory and doing other work, which is why the two rounds after the change differ so much. What holds is that
both are faster than both before it. The limits at higher rates have not been measured.

### What security and the audit histories cost

Server-side prices, the status histories, the restricted database users and the broker's login came before the relay was made faster.
40 orders a second for 20 s, on the same laptop with little else running, in the order A, B, C, C, B, A:

| Version | Confirmed after (p95) |
|---|---|
| A: before them (`e1c8cfd`) | 6.5 s, 5.7 s |
| B: with them (`2fac39c`) | 44.7 s, 11.4 s |
| C: with the faster relay, 6 partitions and TLS to the broker (`b26de61`) | 2.6 s, 3.1 s |

They made each message a little more work, and with one message handled at a time that was enough for queues to form. How much is not
certain: in the first round of B the API was slow as well, so something else was in the way. With messages handled side by side, all of it
together is faster than the version without it.

### What to take from it

- **Each time, something finished one thing before it started the next.** The age of the oldest waiting operation, the wait in the
  outbox and the consumer's backlog showed where. The API's latency did not.
- **A bottleneck that is removed uncovers the next.** The relay's fix was only worth something together with the partitions.
- **The rest is mostly polling.** Below 40 orders a second most of the 2 to 3 seconds is waiting for relays, which is the price named in
  [trade-off 2](#2-at-least-once-delivery-with-an-outbox-and-idempotent-consumers-not-kafka-eos-or-cdc).

## Reading order

The decisions build on each other, so this order works for reading them all:

1. [ADR 0001: Transactional outbox](adr/0001-transactional-outbox.md)
2. [ADR 0002: Idempotent consumers, retries and dead letters](adr/0002-idempotent-consumers-retries-and-dead-letters.md)
3. [ADR 0003: Order saga](adr/0003-order-saga.md)
4. [ADR 0005: Payment provider](adr/0005-payment-provider.md)
5. [ADR 0007: Double-entry ledger](adr/0007-double-entry-ledger.md)
6. [ADR 0006: Reconciliation](adr/0006-reconciliation.md)
7. [ADR 0004: HTTP authentication](adr/0004-http-authentication.md)
8. [ADR 0009: Least privilege](adr/0009-least-privilege.md)
9. [ADR 0008: Distributed tracing](adr/0008-distributed-tracing.md)

Then, to see it work:

- [Operating the pipeline](operations.md): the dashboard, finding one order, and what to do about each alert
- [System tests](../tests/system/README.md): what is broken on purpose, and why the state stays consistent
- [Load test](../tests/load/README.md): how to run it, and the full findings
- [Reconciliation](../tools/reconciliation/README.md): every kind of disagreement, and what to do about it
- [Roadmap](roadmap.md): what was built in which order
