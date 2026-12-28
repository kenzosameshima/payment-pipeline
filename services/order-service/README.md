# Order Service

Takes orders and drives each one through payment and stock as a **saga**: authorize the payment, reserve the
stock, settle the payment. When a step fails or never answers, the steps already taken are undone. It owns its
database (`orders`, port 5435 locally). The saga's design and trade-offs are in
[ADR 0003](../../docs/adr/0003-order-saga.md); the outbox, the dedup record, retries and dead letters come from the
shared [messaging library](../../libs/messaging/README.md), and the verification of tokens from the shared
[http-security library](../../libs/http-security/README.md).

## Placing an order

```bash
# from the repository root, for the local stack only
TOKEN=$(scripts/dev-token.sh alice orders:write orders:read)
PRICES=$(scripts/dev-token.sh paula prices:operate)

# an item without a price cannot be ordered
curl -X PUT localhost:8083/api/v1/prices/WIDGET-1/USD -H "Authorization: Bearer $PRICES" -H 'Content-Type: application/json' -d '{"unitPrice":"50.25"}'
curl -X PUT localhost:8083/api/v1/prices/GADGET-9/USD -H "Authorization: Bearer $PRICES" -H 'Content-Type: application/json' -d '{"unitPrice":"25"}'

curl -i -X POST localhost:8083/api/v1/orders -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: order-2026-10-04-001' \
  -d '{"items":[{"sku":"WIDGET-1","quantity":2},{"sku":"GADGET-9","quantity":1}],"amount":"125.50","currency":"USD"}'
# HTTP/1.1 202   Location: /api/v1/orders/7b1c6e2a-...
# {"id":"7b1c6e2a-...","status":"AWAITING_PAYMENT","amount":125.5000,"currency":"USD",
#  "items":[{"sku":"GADGET-9","quantity":1,"unitPrice":25.0000},{"sku":"WIDGET-1","quantity":2,"unitPrice":50.2500}],
#  "paymentId":null,"failureReason":null,...}

# poll until it is no longer AWAITING_* or CANCELLING
curl -H "Authorization: Bearer $TOKEN" localhost:8083/api/v1/orders/7b1c6e2a-...
# what needs a person, whoever placed it
curl -H "Authorization: Bearer $(scripts/dev-token.sh olga orders:operate)" 'localhost:8083/api/v1/orders?status=NEEDS_ATTENTION'
```

- **`202 Accepted`.** The order and its first command are committed together, so an order is never half created, but
  it is not confirmed yet: poll `GET /api/v1/orders/{id}` for its status.
- **Idempotent.** The same `Idempotency-Key` with the same request returns the same order and starts one saga,
  even when 30 requests race. The answer is the order as it is now, so a client that lost a response and retries
  sees the latest status, not the one the first response had. The same key with a different request is refused
  (`409`). Lines of a repeated SKU are added up, so the order of lines does not matter. **Keys belong to the caller**:
  two callers can use the same key, and each gets its own order.
- **Priced here.** An order costs what its items cost when it is placed, in the currency it asks for. `amount` is optional and
  is only the total the customer was shown: if the order costs anything else, it is refused with `409` and nothing is ordered.
  The answer's `amount` says what it costs now, so the client can show that and ask again with the same key. A client that sends no
  `amount` accepts any price. An item without a price in the currency is refused with `400`.
- **Validated.** An amount takes at most 15 integer digits and the decimals its currency has (2 for USD, none for
  JPY), the currency is a known ISO code, an order has 1 to 100 lines with quantities 1 to 1,000,000.

### Prices

`PUT /api/v1/prices/{sku}/{currency}` with `{"unitPrice":"50.25"}` sets a price, `GET /api/v1/prices/{sku}` lists it in every
currency. A new price is for new orders: an order keeps the `unitPrice` of each item, and a retry of an earlier request returns
that order whatever the price is now. Prices are only ever added to the table, with who set them and when, so it stays known what
something cost at any time.

There is no way to take an item off sale by its price; set its stock to 0. Orders from before the service had prices show
`unitPrice` as null. **When upgrading, set the prices first thing:** until then every new order is refused.

## Who may do what

| Request | Scope | Whose orders |
|---------|-------|--------------|
| `POST /api/v1/orders` | `orders:write` | The order belongs to the token's subject (`sub`) |
| `PUT /api/v1/prices/{sku}/{currency}` | `prices:operate` | |
| `GET /api/v1/prices/{sku}` | `orders:write`, `orders:read` or `prices:operate` | |
| `GET /api/v1/orders/{id}` | `orders:read` | The caller's own |
| `GET /api/v1/orders/{id}` | `orders:operate` | Anybody's |
| `GET /api/v1/orders?status=` | `orders:operate` | Everybody's |
| `GET /api/v1/orders/export` | `orders:operate` or `reconciliation:read` | Everybody's |
| `POST /api/v1/orders/{id}/retry` | `orders:operate` | Anybody's |
| `POST /api/v1/orders/{id}/resolve` | `orders:operate` | Anybody's |
| `POST /api/v1/orders/{id}/refund` | `orders:operate` | Anybody's |
| `GET /api/v1/orders/{id}/interventions` | `orders:operate` | Anybody's |
| `GET /api/v1/orders/{id}/history` | `orders:operate` | Anybody's |

- Without a valid token the answer is `401`; without the scope, or for a route that has no rule, `403`. Both are problem
  details, like the service's other errors, and neither says why.
- **Somebody else's order answers `404`**, exactly like an id that does not exist, so ids cannot be tried out.
- **Orders placed before orders had an owner** belong to nobody: only `orders:operate` reads them. An idempotency key that one
  of them used is refused with `409` for everybody. It might be a late retry, so it is not placed a second time, and it
  might be somebody else, so the order is not shown.

The reasons are in [ADR 0004](../../docs/adr/0004-http-authentication.md).

## What an order goes through

```
AWAITING_PAYMENT --PaymentAuthorized--> AWAITING_STOCK --StockReserved--> AWAITING_SETTLEMENT --PaymentSettled--> CONFIRMED
     |                                       |                                  |
     +--PaymentDeclined--> REJECTED          +--StockReservationFailed--+       +--PaymentSettlementRejected--+
     +--timeout-----------------+            +--timeout-----------------+                                   |
                                v                                        v                                   v
                         CANCELLING (void payment)        CANCELLING (void payment, release stock)   CANCELLING (both)
                                | PaymentVoided / PaymentRefunded / StockReleased, each clearing its pending flag
                                v
                            CANCELLED

CONFIRMED --operator: refund--> CANCELLING (refund payment, release stock)

unanswered after the retries, a refused void or refund, or a settlement or refund of the wrong payment --> NEEDS_ATTENTION

NEEDS_ATTENTION --late answer----------------------------> CONFIRMED or CANCELLED
                --operator: retry, compensation pending--> CANCELLING
                --operator: retry, none pending----------> AWAITING_SETTLEMENT
                --operator: confirm, none pending--------> CONFIRMED
                --operator: refund, money taken----------> CANCELLING (refund payment, release stock)
                --operator: cancel, payment unknown------> CANCELLING (void payment, release stock)
                --operator: cancel, payment undone or
                            undoing it was refused-------> CANCELLED
```

| Status | Meaning |
|--------|---------|
| `AWAITING_PAYMENT` / `AWAITING_STOCK` / `AWAITING_SETTLEMENT` | Waiting for that step's answer; a deadline is running |
| `CANCELLING` | A step failed or timed out, or the order is being refunded, and what was done is being undone |
| `CONFIRMED` | Paid and stocked; an operator can still refund it |
| `CANCELLED` | Undone after a failure, or refunded; `failureReason` says why |
| `REJECTED` | The payment was declined; nothing to undo; `failureReason` is the decline reason |
| `NEEDS_ATTENTION` | Automation has given up; `failureReason` says what a person must do |

### When things go wrong

- **A step answers with a failure.** A decline rejects the order. A stock shortage voids the payment's
  authorization. A rejected settlement releases the stock and voids the payment.
- **A participant never answers.** After its timeout (`saga.timeouts.*`, 30 s by default) an unanswered
  authorization or reservation is cancelled, with the undoing steps for whatever might have happened. An
  unanswered undoing step is sent again, up to `saga.max-retries` times, then the order needs a person.
- **Settlement is never undone by the saga.** It is the point of no return: money moves. If it is not answered, it is asked
  again, and after the retries the order goes to `NEEDS_ATTENTION`, because the settlement may have happened and
  the answer been lost. A confirmation that arrives late still resolves the order to `CONFIRMED`; late
  confirmations of an undoing step resolve a stuck cancellation the same way.
- **A payment that cannot be voided** (it is already settled) sends the order to `NEEDS_ATTENTION`: only a refund
  can fix that, and an operator has to ask for it. The order remembers that the money was taken, also when it hears so from a
  settlement that arrives too late.
- **A refund that is not confirmed.** It is sent again like the other undoing steps. If the provider refuses it, or the
  retries run out, the order goes to `NEEDS_ATTENTION`.
- **A payment that is not the order's.** An authorization for another amount or currency is voided. A settlement of
  another payment or amount sends the order to `NEEDS_ATTENTION`, because money has moved. So does a refund of another one.
- **Late or repeated answers.** An answer that does not fit the order's state (a reservation confirmed after the
  order was cancelled) is ignored; the release sent after it undoes the reservation. A redelivered event does
  nothing.

### What an operator can do

Retry and resolve are for an order in `NEEDS_ATTENTION`, refund also for a `CONFIRMED` one. Anything the order's state does not
allow is refused with `409` and says why. All three need a note of at most 500 characters.

```bash
TOKEN=$(scripts/dev-token.sh olga orders:operate)
curl -X POST localhost:8083/api/v1/orders/7b1c6e2a-.../retry -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"note":"the payment provider is back"}'
curl -X POST localhost:8083/api/v1/orders/7b1c6e2a-.../refund -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"note":"the customer sent it back"}'
curl -X POST localhost:8083/api/v1/orders/7b1c6e2a-.../resolve -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"status":"CANCELLED","note":"paid back by bank transfer, ticket 4711"}'
```

| What `failureReason` says | What to do |
|---------------------------|------------|
| The settlement was not confirmed | Retry. Or cancel: the payment is voided, and if that finds it taken, refund it |
| Still pending: payment void | Retry. Cancelling does the same and records that the order is given up |
| The payment could not be voided and must be refunded; or another payment or amount was settled | Refund |
| The payment could not be voided (and nothing about a refund) | Release the hold at the provider, then cancel |
| Still pending: payment refund | Retry. The order cannot be closed until the refund is answered |
| The payment could not be refunded and must be voided | Retry or cancel: the settlement may still be on its way, and the void finds out |
| The payment could not be refunded; or another payment or amount was refunded | Pay the customer back outside the system, then cancel with a note that says how |
| Still pending: stock release, and nothing else | Retry, or cancel to stop waiting |

The reason grows with what happens to the order, so the last part of it is the one that counts.

- **Retry** asks again for what was left unanswered: the pending undoing steps, or else the settlement. The attempts start
  again, so the order finishes on an answer or comes back to `NEEDS_ATTENTION`. Asking twice is safe: a payment that was settled
  or refunded is not settled or refunded again, the answer is repeated. It is refused if the money is known to be taken and a
  void is pending, because only a refund helps then.
- **Refund** gives the money back and releases the stock, for a `CONFIRMED` order or for one whose money is known to have been
  taken. The answer says `CANCELLING`, and the order is `CANCELLED` once both are confirmed. An order is refunded once: a second
  request is refused.
- **Resolve as `CONFIRMED`** closes the order, so check at the provider that the payment was taken. It is refused while an
  undoing step is pending, a refund included, because the stock or the payment may already be gone.
- **Resolve as `CANCELLED`** never leaves a possible charge unnoticed. If nobody knows whether the money was taken, the payment is
  voided and the stock released first, so the answer says `CANCELLING`. If it was taken, or its refund was never answered, it is
  refused. It closes the order at once, and releases the stock again, only if the payment was voided or refunded, or if undoing it
  was refused and you have settled it outside the system.
- **Orders from before refunds existed** do not know whether their money was taken. If one says that it must be refunded, retry it
  first: the void is refused again, and then it can be refunded.
- **A closed order stays closed.** Later answers no longer change it.
- **Everything is recorded**, in the transaction that does it: `GET /api/v1/orders/{id}/interventions` lists who did what,
  when and why, oldest first.

### History

`GET /api/v1/orders/{id}/history` (`orders:operate`) lists every status an order has had, oldest first: `statusBefore`, `statusAfter`, `cause`,
`causeId`, `actor`, `reason` and `changedAt`.

| `cause` | `causeId` | `actor` |
|---------|-----------|---------|
| `PLACED` | | The customer |
| The type of an event, such as `PAYMENT_AUTHORIZED` | The event's id | |
| `TIMEOUT` | | |
| `RETRY`, `RESOLVE`, `REFUND` | | The operator |

- **The database writes it**, with a trigger, so no change of a status can go without a row, not even one made by hand. That one has the
  cause `DATABASE` and the database user as its actor.
- **Rows are only ever added.** The database refuses to change or delete them, and the same goes for the interventions and the prices.
- It begins with the version that introduced it. An order from before has no earlier rows.

### Export

`GET /api/v1/orders/export?after=<id>&limit=<1..500, default 500>` returns orders by id, strictly after the given one, as
`{"id","status","paymentId","amount","currency","updatedAt"}`. The amount is text and `paymentId` is null if there is none.
Pass the last id of a page to get the next, until a page is empty. It is not a snapshot: an order placed during the paging can
be missed, and pages are read at different moments. Ids are ordered as text, which is not how Java's `UUID.compareTo` does it.

## Guarantees

- **Exactly once.** Each event is claimed by its id in the transaction that applies it, so a redelivery does
  nothing and 20 concurrent deliveries apply it once.
- **One thing at a time per order.** The order's row is locked while an event or a timeout is applied. Two
  contradictory answers racing for one order cannot both win (removing the lock makes that test fail at once), and
  neither can an answer and a timeout, or two operators.
- **Commands are sent if and only if the state change that decided them committed.** They go through the
  transactional outbox, keyed by order id, so a participant applies the commands of one order in the order they
  were sent: an undo never overtakes the step it undoes.
- **Timeouts are shared work.** The scan locks with `SKIP LOCKED`, so several instances split the overdue orders
  and none is handled twice (30 overdue orders and 4 simultaneous scans: each handled once).

## Messages

Commands, on `payment.commands` and `inventory.commands`, keyed by `orderId` (see the
[payment](../payment-service/README.md#commands) and [inventory](../inventory-service/README.md#commands)
READMEs for their contracts): `AuthorizePayment`, `SettlePayment`, `VoidPayment`, `RefundPayment`, `ReserveStock`,
`ReleaseStock`.
Every retry is a new command with a new id.

Events consumed, from `payment.events` and `inventory.events`: `PaymentAuthorized`, `PaymentDeclined`,
`PaymentSettled`, `PaymentSettlementRejected`, `PaymentVoided`, `PaymentVoidRejected`, `PaymentRefunded`,
`PaymentRefundRejected`, `StockReserved`, `StockReservationFailed`, `StockReleased`. The order is the event's `orderId`, never the
payment's merchant reference, which is free text. Anything else on those topics is skipped, including payments made over the payment
service's HTTP API for no order. A message that cannot be read goes to `<topic>.DLT`, whose headers say which
consumer group sent it.

## Operating it

| Metric | Meaning |
|--------|---------|
| `orders_by_status{status}` | Orders now in each status. **Alert on `NEEDS_ATTENTION` > 0.** Orders piling up in an `AWAITING_*` status mean a participant is slow or down |
| `orders_placed_total` | Orders accepted |
| `orders_saga_transitions_total{to}` | Transitions, counted after commit |
| `orders_confirmation_seconds` | Histogram of the time from placing an order to its confirmation |
| `orders_saga_timeouts_total{status}` | Waits that ran past their deadline |
| `orders_saga_events_total{outcome}` | `applied`, `duplicate`, `ignored_stale`, `ignored_unknown_order`, `not_for_saga` |

A dashboard and alerts for all services are in [Operating the pipeline](../../docs/operations.md).

From the library: `outbox_oldest_pending_age_seconds` (alert on this one) and `messaging_consumer_*`.

| Setting | Default | Meaning |
|---------|---------|---------|
| `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` or `public-key-location` | none, required | The key tokens are verified with; the service does not start without one |
| `http-security.issuer` | none, required | The only token issuer accepted |
| `saga.timeouts.payment` / `stock` / `settlement` / `compensation` | `30s` each | How long each wait lasts before the saga acts |
| `saga.max-retries` | `3` | Re-sends of a settlement or of the undoing steps before `NEEDS_ATTENTION` |
| `saga.timeout-scan.interval` | `2s` | How often overdue orders are looked for |

Endpoints: `/actuator/health/liveness` and `/actuator/health/readiness` (public), `/actuator/prometheus` (needs a token with
the scope `metrics:read`).

## Running and testing

```bash
docker compose up --build        # the whole stack; the order service is on :8083
./mvnw -pl services/order-service test      # needs Docker
```

| Suite | What it proves |
|-------|----------------|
| `SagaEventParserTest` | Which messages are the saga's, which are skipped (not an order's, an unknown type), which are malformed |
| `OrderSagaTest` | Real PostgreSQL: the happy path and every failure path, redelivery, stale and unknown-order events, 20 concurrent deliveries, **two contradictory answers racing (exactly one wins)**, and a failure while sending a command leaving the order where it was |
| `OrderSagaTimeoutTest` | Every wait running out: cancel or retry, only unconfirmed steps resent, the settlement retried and never undone, `NEEDS_ATTENTION`, late confirmations healing the order, finished orders never timed out, **4 simultaneous scans handle 30 overdue orders once each** |
| `OrderInterventionTest` | Real PostgreSQL: retrying a settlement and pending compensations, a retry unanswered again, confirming by hand, **cancelling by hand for every way the payment can stand**, **no confirming an order that is being undone**, late answers after it, two operators or an operator and an answer at once, the record |
| `OrderRefundTest` | Real PostgreSQL: refunding a confirmed order and one whose void came too late, who is refused and why, a refund that is refused, unanswered, retried, answered late or for another payment, **two operators refunding at once send one refund** |
| `OrderOperatorApiTest` | Real PostgreSQL over HTTP: retry, resolve, refund, interventions and export, with their scopes, validation, refusals and paging |
| `OrderApiTest` | Real PostgreSQL over HTTP: 202 and the saga's first command, a replay identical to the original while the order has not moved (the saga is off in this suite), 30 concurrent requests with one key, reuse of a key, validation, reading and listing, metrics |
| `OrderPricingTest` | Real PostgreSQL over HTTP: what is charged comes from the prices, **another total than that is refused**, unpriced items, a price that changes between an order and its retry, who may set prices |
| `OrderAccessTest` | Real PostgreSQL over HTTP: tokens that are missing or cannot be trusted, each operation's scope, a route without a rule, **somebody else's order answering exactly like an unknown one**, one key used by two callers, orders without an owner, no start without a key |
| `OrderHistoryTest` | Real PostgreSQL: every status with its cause and who asked for it, **a change made by hand in the database shows as one**, rows that cannot be changed or deleted |
| `OrderOwnerMigrationTest` | Real PostgreSQL: the migration keeps older orders and gives them to nobody, and makes keys unique per owner |
| `OrderPaymentKnowledgeMigrationTest` | Real PostgreSQL: the migration keeps what is pending, claims nothing about the money of older orders, and allows a void or a refund, never both |
| `OrderSagaKafkaTest` | Real PostgreSQL and Redpanda, with the payment and inventory services played by a scripted simulator: confirmed, refunded, declined, short stock, rejected settlement, participants that never answer, a cancellation retried until confirmed, an unconfirmed settlement healed by a late answer, every event delivered twice, non-order and malformed events |
