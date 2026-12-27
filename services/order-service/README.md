# Order Service

Takes orders and drives each one through payment and stock as a **saga**: authorize the payment, reserve the
stock, settle the payment. When a step fails or never answers, the steps already taken are undone. It owns its
database (`orders`, port 5435 locally). The saga's design and trade-offs are in
[ADR 0003](../../docs/adr/0003-order-saga.md); the outbox, the dedup record, retries and dead letters come from the
shared [messaging library](../../libs/messaging/README.md), and the verification of tokens from the shared
[http-security library](../../libs/http-security/README.md).

## Placing an order

```bash
TOKEN=$(scripts/dev-token.sh alice orders:write orders:read)      # from the repository root, for the local stack only

curl -i -X POST localhost:8083/api/v1/orders -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: order-2026-10-04-001' \
  -d '{"items":[{"sku":"WIDGET-1","quantity":2},{"sku":"GADGET-9","quantity":1}],"amount":"125.50","currency":"USD"}'
# HTTP/1.1 202   Location: /api/v1/orders/7b1c6e2a-...
# {"id":"7b1c6e2a-...","status":"AWAITING_PAYMENT","amount":125.5000,"currency":"USD",
#  "items":[{"sku":"GADGET-9","quantity":1},{"sku":"WIDGET-1","quantity":2}],"paymentId":null,"failureReason":null,...}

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
- **Validated.** The amount takes at most 15 integer digits and the decimals its currency has (2 for USD, none for
  JPY), the currency is a known ISO code, an order has 1 to 100 lines with quantities 1 to 1,000,000.

## Who may do what

| Request | Scope | Whose orders |
|---------|-------|--------------|
| `POST /api/v1/orders` | `orders:write` | The order belongs to the token's subject (`sub`) |
| `GET /api/v1/orders/{id}` | `orders:read` | The caller's own |
| `GET /api/v1/orders/{id}` | `orders:operate` | Anybody's |
| `GET /api/v1/orders?status=` | `orders:operate` | Everybody's |
| `GET /api/v1/orders/export` | `orders:operate` or `reconciliation:read` | Everybody's |
| `POST /api/v1/orders/{id}/retry` | `orders:operate` | Anybody's |
| `POST /api/v1/orders/{id}/resolve` | `orders:operate` | Anybody's |
| `GET /api/v1/orders/{id}/interventions` | `orders:operate` | Anybody's |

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
                                | PaymentVoided / StockReleased, each clearing its pending flag
                                v
                            CANCELLED

unanswered after the retries, a refused void, or a settlement of the wrong payment --> NEEDS_ATTENTION

NEEDS_ATTENTION --late answer----------------------------> CONFIRMED or CANCELLED
                --operator: retry, compensation pending--> CANCELLING
                --operator: retry, none pending----------> AWAITING_SETTLEMENT
                --operator: confirm, none pending--------> CONFIRMED
                --operator: cancel, none pending---------> CANCELLING (both)
                --operator: cancel, compensation pending-> CANCELLED
```

| Status | Meaning |
|--------|---------|
| `AWAITING_PAYMENT` / `AWAITING_STOCK` / `AWAITING_SETTLEMENT` | Waiting for that step's answer; a deadline is running |
| `CANCELLING` | A step failed or timed out and the earlier ones are being undone |
| `CONFIRMED` | Paid and stocked |
| `CANCELLED` | Undone after a failure; `failureReason` says why |
| `REJECTED` | The payment was declined; nothing to undo; `failureReason` is the decline reason |
| `NEEDS_ATTENTION` | Automation has given up; `failureReason` says what a person must do |

### When things go wrong

- **A step answers with a failure.** A decline rejects the order. A stock shortage voids the payment's
  authorization. A rejected settlement releases the stock and voids the payment.
- **A participant never answers.** After its timeout (`saga.timeouts.*`, 30 s by default) an unanswered
  authorization or reservation is cancelled, with the undoing steps for whatever might have happened. An
  unanswered undoing step is sent again, up to `saga.max-retries` times, then the order needs a person.
- **Settlement is never undone.** It is the point of no return: money moves. If it is not answered, it is asked
  again, and after the retries the order goes to `NEEDS_ATTENTION`, because the settlement may have happened and
  the answer been lost. A confirmation that arrives late still resolves the order to `CONFIRMED`; late
  confirmations of an undoing step resolve a stuck cancellation the same way.
- **A payment that cannot be voided** (it is already settled) sends the order to `NEEDS_ATTENTION`: only a refund
  can fix that.
- **A payment that is not the order's.** An authorization for another amount or currency is voided. A settlement of
  another payment or amount sends the order to `NEEDS_ATTENTION`, because money has moved.
- **Late or repeated answers.** An answer that does not fit the order's state (a reservation confirmed after the
  order was cancelled) is ignored; the release sent after it undoes the reservation. A redelivered event does
  nothing.

### What an operator can do

For an order in `NEEDS_ATTENTION`, and only then (`409` otherwise). Both need a note of at most 500 characters.

```bash
TOKEN=$(scripts/dev-token.sh olga orders:operate)
curl -X POST localhost:8083/api/v1/orders/7b1c6e2a-.../retry -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"note":"the payment provider is back"}'
curl -X POST localhost:8083/api/v1/orders/7b1c6e2a-.../resolve -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"status":"CANCELLED","note":"refunded at the provider, ticket 4711"}'
```

- **Retry first.** It asks again for what was left unanswered: the pending undoing steps, or else the settlement. The
  attempts start again, so the order finishes on an answer or comes back to `NEEDS_ATTENTION`. Asking twice is safe: a
  payment that was settled is not settled again, the answer is repeated.
- **Resolve as `CONFIRMED`** closes the order, so check at the provider that the payment was taken. It is refused while an
  undoing step is pending, because the stock or the payment may already be gone.
- **Resolve as `CANCELLED`, nothing being undone yet** (the settlement was never confirmed): the payment is voided and the
  stock released first, so the answer says `CANCELLING`, and the order is `CANCELLED` once both are confirmed. If the money
  was taken, the void is refused and the order comes back to `NEEDS_ATTENTION`, to be refunded.
- **Resolve as `CANCELLED`, an undoing step pending** (the void was refused, or never answered): closes the order at once and
  releases the stock. It does **not** void or refund the payment, so do that at the provider first. If the void was only never
  answered, retry instead: the payment may still be taken. The reconciliation checks the payments of orders closed this way.
- **A closed order stays closed.** Later answers no longer change it.
- **Everything is recorded**, in the transaction that does it: `GET /api/v1/orders/{id}/interventions` lists who did what,
  when and why, oldest first.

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
READMEs for their contracts): `AuthorizePayment`, `SettlePayment`, `VoidPayment`, `ReserveStock`, `ReleaseStock`.
Every retry is a new command with a new id.

Events consumed, from `payment.events` and `inventory.events`: `PaymentAuthorized`, `PaymentDeclined`,
`PaymentSettled`, `PaymentSettlementRejected`, `PaymentVoided`, `PaymentVoidRejected`, `StockReserved`,
`StockReservationFailed`, `StockReleased`. The order is the event's `orderId`, never the
payment's merchant reference, which is free text. Anything else on those topics is skipped, including payments made over the payment
service's HTTP API for no order. A message that cannot be read goes to `<topic>.DLT`, whose headers say which
consumer group sent it.

## Operating it

| Metric | Meaning |
|--------|---------|
| `orders_by_status{status}` | Orders now in each status. **Alert on `NEEDS_ATTENTION` > 0.** Orders piling up in an `AWAITING_*` status mean a participant is slow or down |
| `orders_placed_total` | Orders accepted |
| `orders_saga_transitions_total{to}` | Transitions, counted after commit |
| `orders_saga_timeouts_total{status}` | Waits that ran past their deadline |
| `orders_saga_events_total{outcome}` | `applied`, `duplicate`, `ignored_stale`, `ignored_unknown_order`, `not_for_saga` |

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
| `OrderInterventionTest` | Real PostgreSQL: retrying a settlement and pending compensations, a retry unanswered again, confirming and cancelling by hand, **a cancelled order that turns out to be paid**, **no confirming an order that is being undone**, late answers after it, two operators or an operator and an answer at once, the record |
| `OrderOperatorApiTest` | Real PostgreSQL over HTTP: retry, resolve, interventions and export, with their scopes, validation, refusals and paging |
| `OrderApiTest` | Real PostgreSQL over HTTP: 202 and the saga's first command, a replay identical to the original while the order has not moved (the saga is off in this suite), 30 concurrent requests with one key, reuse of a key, validation, reading and listing, metrics |
| `OrderAccessTest` | Real PostgreSQL over HTTP: tokens that are missing or cannot be trusted, each operation's scope, a route without a rule, **somebody else's order answering exactly like an unknown one**, one key used by two callers, orders without an owner, no start without a key |
| `OrderOwnerMigrationTest` | Real PostgreSQL: the migration keeps older orders and gives them to nobody, and makes keys unique per owner |
| `OrderSagaKafkaTest` | Real PostgreSQL and Redpanda, with the payment and inventory services played by a scripted simulator: confirmed, declined, short stock, rejected settlement, participants that never answer, a cancellation retried until confirmed, an unconfirmed settlement healed by a late answer, every event delivered twice, non-order and malformed events |
