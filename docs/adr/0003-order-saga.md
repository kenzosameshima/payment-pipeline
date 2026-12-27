# ADR 0003: Coordinate an order across services with an orchestrated saga

Status: accepted

## Context

Placing an order takes three steps in three services, each with its own database: the payment service authorizes
and settles the payment, and the inventory service holds the stock. There is no transaction that spans them, and
there should not be: two-phase commit across services makes each one's availability depend on the others, and
Kafka and PostgreSQL cannot take part in one together anyway. So the steps commit one by one, and when a later
one fails the earlier ones have to be undone by further steps. That is a saga.

## Decision

**Orchestration, not choreography.** The order service owns the saga and tells the others what to do with
commands; they answer with events. It is one place that can be read to know what an order does, one state
machine to test, and one place that knows an order is stuck. Choreography (each service reacting to the others'
events) would spread that logic across three services, with no one place to see an order's state or to put a
timeout.

**The order of the steps follows how hard each is to undo.**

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
```

1. **Authorize the payment** (a hold: easy to void). 2. **Reserve the stock** (a hold: easy to release).
3. **Settle the payment**: money moves. It is the **pivot**: the last step that can fail, and one that cannot
be undone, so everything that can fail comes before it.

**Compensations are idempotent, retried commands that always answer.** Voiding a payment and releasing stock can
be sent again until the saga hears. A compensation always answers, even if there was nothing to undo (a payment
already voided, a hold already released, an order that never had a payment), so a retry converges instead of waiting for an answer that was never
going to come. The answer may be redundant, which is harmless: the saga ignores an answer it no longer needs.

A compensation for something that never happened is also remembered: the payment service keeps the ids of orders voided
before they had a payment, and the inventory service a released reservation, so a step that turns up after its own
undoing (a dead letter someone reprocesses) does nothing.

**A payment is linked to its order by a field only commands can set.** Payment events carry an `orderId` if, and only
if, the payment was made by an `AuthorizePayment` command. The link used to be the merchant reference, which is free text
on the payment service's HTTP API, so a payment of 0.01 made there with an order's id in it could confirm an order of
500. The HTTP API also refuses to authorize or settle an order's payment. As a second guard, the saga compares the
amount, the currency and the payment id with the order's: a wrong authorization is voided, and a wrong settlement goes to
`NEEDS_ATTENTION`.

**The pivot is retried, never compensated.** If a settlement is not answered, the saga cannot tell "it did not
happen" from "it happened and the answer was lost", and undoing it blindly could cancel a payment that was
taken. It asks again (with a new command id each time), and after the retries it moves the order to
`NEEDS_ATTENTION` for a person. A late `PaymentSettled` still resolves such an order to `CONFIRMED`.

**Timeouts are deadlines in the database, scanned.** Each wait stamps `deadline_at` on the order, and a scheduled
scan handles the orders past it. An unanswered authorization or reservation is cancelled (with the compensations
for whatever might have happened); an unanswered settlement or compensation is retried. The scan reads with
`FOR UPDATE SKIP LOCKED`, so several instances share the work and an order is never handled twice at once.

**One order at a time, exactly once.** Every event is applied in a transaction that first claims its id (a
redelivery does nothing) and then locks the order's row. The same lock is taken by the timeout scan, so an
answer and a timeout for one order cannot interleave. An event that does not fit the order's state (a late answer
to a step already abandoned) is ignored, never applied. Commands go out through the transactional outbox, in
the transaction that decided to send them, keyed by order id so a participant applies the commands of one order
in the order they were sent: a compensation cannot overtake the step it undoes.

**Every outcome is visible.** Orders end as `CONFIRMED`, `REJECTED` (declined: nothing to undo), `CANCELLED`
(undone), or `NEEDS_ATTENTION` (automation has given up). The status and the reason are on the order, and
`orders_by_status{status="NEEDS_ATTENTION"}` is the metric to alert on.

**An operator retries or closes, and nothing else.** `NEEDS_ATTENTION` would otherwise be a dead end unless a late answer
turned up.

- *Retry* puts the order back where it was waiting, `CANCELLING` if a compensation is pending and `AWAITING_SETTLEMENT` if
  not, and sends the same commands again. It needs no logic of its own: the participants are idempotent by state, and the
  existing answers and timeouts finish the order or bring it back.
- *Resolve as CONFIRMED* closes the order after a person has checked the payment. It is refused while a compensation is
  pending. That is enough: an order reaches `NEEDS_ATTENTION` with nothing pending only from the settlement, before anything
  was undone, because the last confirmed compensation makes it `CANCELLED`.
- *Resolve as CANCELLED with nothing pending* starts the usual compensation instead of closing the order. The settlement may
  have happened or still happen, and the void finds out: it is applied after the settlement, waits for a capture that has
  no answer ([ADR 0005](0005-payment-provider.md)), and is refused if the money was taken. Then the order is back in `NEEDS_ATTENTION` with the void
  pending.
- *Resolve as CANCELLED with a compensation pending* closes the order at once. This is how an order whose void was refused
  ends after its refund. The stock is released again, which is safe to repeat; the payment is left to the person.
- Both take the order's lock, so two operators, or an operator and a late answer, take turns, and the second finds the order
  no longer in `NEEDS_ATTENTION`. After an order is closed every later answer is ignored.
- Who did what, and why, is written to `order_interventions` in the same transaction and never changed.

The saga cannot check what the operator says about the payment of an order it closes at once. A `PaymentSettled` that arrives
after that is ignored, so an order closed without its refund has been paid for. The reconciliation checks those orders: it
reads the orders' export and compares them with their payments.

## Consequences

- **The client sees an asynchronous order.** `POST /orders` answers `202 Accepted` once the order and its first
  command are committed; the client polls `GET /orders/{id}`. An order is never "half created".
- **The saga is as available as its slowest step needs it to be, no more.** A participant that is down does not
  fail the request; it delays the order, and the timeouts decide when that becomes a cancellation.
- **A late answer can arrive after the saga moved on.** A reservation answered after the order was cancelled is
  ignored, and the release the saga sent after it (same key, so applied after it) undoes it. That sequence is
  tested, not assumed.
- **Compensation can fail too, and then a person is needed.** A void is refused if the payment is already
  settled; the order goes to `NEEDS_ATTENTION` with the reason, because only a refund can fix that.
- **The participants' APIs are part of the saga's correctness.** A command must be idempotent by state, answer
  every outcome, and (for compensations) always answer. They are tested for exactly that.
- **No isolation.** Another reader can see an order mid-saga, or stock that is held for an order that will be
  cancelled. The status makes this visible, and holds (reserved stock, an authorization) are the kind of
  intermediate state that is safe to expose; it is the usual price of a saga.

- **Deploying the `orderId` link has an order.** Ledger first (it must accept a void that has no payment), then
  payment, then order. An order service that is ahead of the payment service ignores events without an `orderId`, and
  its orders time out and are cancelled.

## Alternatives considered

- **Choreography.** Fewer moving parts at first, but the sequence, the compensation and the timeouts end up
  scattered, and "what state is this order in" has no answer without joining three services' data.
- **A workflow engine (Temporal, Camunda).** The right tool when sagas multiply; for one, the state machine and a
  timeout scan are small enough to own, and this repository is about showing how they work.
- **Two-phase commit / distributed transactions.** Couples the services' availability and is not supported across
  PostgreSQL and Kafka.
- **Reserve stock before authorizing payment.** Equally valid; authorizing first fails fast on a declined card
  without touching stock, and both are holds that can be undone.
