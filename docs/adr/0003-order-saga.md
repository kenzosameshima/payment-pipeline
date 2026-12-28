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
                                | PaymentVoided / PaymentRefunded / StockReleased, each clearing its pending flag
                                v
                            CANCELLED

CONFIRMED, or NEEDS_ATTENTION with the money taken --operator: refund--> CANCELLING (refund payment, release stock)
```

1. **Authorize the payment** (a hold: easy to void). 2. **Reserve the stock** (a hold: easy to release).
3. **Settle the payment**: money moves. It is the **pivot**: the last step that can fail, and one that the saga
never undoes by itself, so everything that can fail comes before it. Giving the money back is a refund, and a person decides that.

**Compensations are idempotent, retried commands that always answer.** Voiding a payment and releasing stock can
be sent again until the saga hears. A compensation always answers, even if there was nothing to undo (a payment
already voided, a hold already released, an order that never had a payment), so a retry converges instead of waiting for an answer that was never
going to come. The answer may be redundant, which is harmless: the saga ignores an answer it no longer needs.

A compensation for something that never happened is also remembered: the payment service keeps the ids of orders voided
before they had a payment, and the inventory service a released reservation, so a step that turns up after its own
undoing (a dead letter someone reprocesses) does nothing.

**A payment is linked to its order by a field only commands can set.** Payment events carry an `orderId` if, and only
if, the payment was made by an `AuthorizePayment` command. The link used to be the merchant reference, which was free text
on the payment service's HTTP API, so a payment of 0.01 made there with an order's id in it could confirm an order of
500. That API no longer makes payments at all ([ADR 0004](0004-http-authentication.md)), and it refuses to authorize or
settle an order's payment. As a second guard, the saga compares the
amount, the currency and the payment id with the order's: a wrong authorization is voided, and a wrong settlement goes to
`NEEDS_ATTENTION`. A refund of another payment or amount does not cancel the order either.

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

**The order remembers whether the money was taken.** A void that was refused because the payment is settled and a void that was
never answered leave the same flag pending, but the first customer has been charged and the second may never be. So `payment_taken`
is set by a `PaymentSettled`, also one that comes too late to confirm the order, and by a `PaymentVoidRejected` whose `status`
is `SETTLED`. The reason is text for people and is never matched. From then on a void cannot finish the order. False means "not
known", which is also what the migration says about older orders: the next answer to a void tells.

**A refund is a compensation that only a person starts.** `RefundPayment` takes the place of the void, and never stands beside
it. It is sent again until it is answered and then goes to `NEEDS_ATTENTION`, like the others. What its rejection means depends on
the payment's `status`:

- `SETTLED`: the provider refused. Asking again repeats the answer, so a person pays the customer back outside the system.
- Anything else: there was nothing to refund, which does not prove that the customer is not charged. An order confirmed by hand may
  have a capture that is still unanswered, and a refund does not wait for it. A void does, so a void is what stays pending.

In the same way, a void rejected with the status `REFUNDED` says that the money is back, and counts as a confirmed refund.

**An operator retries, refunds or closes, and nothing else.** `NEEDS_ATTENTION` would otherwise be a dead end unless a late answer
turned up.

- *Retry* puts the order back where it was waiting, `CANCELLING` if a compensation is pending and `AWAITING_SETTLEMENT` if
  not, and sends the same commands again. It needs no logic of its own: the participants are idempotent by state, and the
  existing answers and timeouts finish the order or bring it back. It is refused if a void is pending for money that was taken:
  the answer is known, and only a refund helps.
- *Refund* gives back the money and the stock of a `CONFIRMED` order (a return), or of one in `NEEDS_ATTENTION` whose money is known
  to have been taken. The order is `CANCELLED` once both are confirmed.
- *Resolve as CONFIRMED* closes the order after a person has checked the payment. It is refused while a compensation is
  pending. That is enough: an order reaches `NEEDS_ATTENTION` with nothing pending only from the settlement, before anything
  was undone, because the last confirmed compensation makes it `CANCELLED`.
- *Resolve as CANCELLED with nothing pending* starts the usual compensation instead of closing the order. The settlement may
  have happened or still happen, and the void finds out: it is applied after the settlement, waits for a capture that has
  no answer ([ADR 0005](0005-payment-provider.md)), and is refused if the money was taken. Then the order is back in `NEEDS_ATTENTION`, to be
  refunded.
- *Resolve as CANCELLED with something pending* never leaves a possible charge unnoticed. What happens depends on the payment:

  | Pending | What is known | Cancelling |
  |---------|---------------|------------|
  | nothing, or a void | the money was taken | refused: refund it |
  | a void | nothing, it was never answered | undoes the order again |
  | a void | refused, the money is only held | closes the order |
  | a refund | nothing, it was never answered | refused: retry it |
  | a refund | refused by the provider, or not the order's payment or amount | closes the order |
  | only the stock | the payment was voided or refunded | closes the order |

  Closing releases the stock again, which is safe to repeat. If undoing the payment was refused, the payment is left to the person,
  and the note is the record of what they did about it.
- All take the order's lock, so two operators, or an operator and a late answer, take turns, and the second finds the order
  no longer in `NEEDS_ATTENTION`. After an order is closed every later answer is ignored.
- Who did what, and why, is written to `order_interventions` in the same transaction and never changed.

The saga cannot check what the operator says about a payment that was settled outside the system, or about one they confirm by hand.
The reconciliation compares those orders with their payments: an order closed after a refused refund still has a `SETTLED` payment,
and one closed after a refused void still has an `AUTHORIZED` one.

## Consequences

- **The client sees an asynchronous order.** `POST /orders` answers `202 Accepted` once the order and its first
  command are committed; the client polls `GET /orders/{id}`. An order is never "half created".
- **The saga is as available as its slowest step needs it to be, no more.** A participant that is down does not
  fail the request; it delays the order, and the timeouts decide when that becomes a cancellation.
- **A late answer can arrive after the saga moved on.** A reservation answered after the order was cancelled is
  ignored, and the release the saga sent after it (same key, so applied after it) undoes it. That sequence is
  tested, not assumed.
- **Compensation can fail too, and then a person is needed.** A void is refused if the payment is already
  settled; the order goes to `NEEDS_ATTENTION` with the reason, because only a refund can fix that. A refund can be refused too.
- **A provider that never answers a refund keeps the order open.** It cannot be closed by hand, because the refund may still happen or
  not. That is deliberate.
- **The participants' APIs are part of the saga's correctness.** A command must be idempotent by state, answer
  every outcome, and (for compensations) always answer. They are tested for exactly that.
- **No isolation.** Another reader can see an order mid-saga, or stock that is held for an order that will be
  cancelled. The status makes this visible, and holds (reserved stock, an authorization) are the kind of
  intermediate state that is safe to expose; it is the usual price of a saga.

- **Deploying the `orderId` link has an order.** Ledger first (it must accept a void that has no payment), then
  payment, then order. An order service that is ahead of the payment service ignores events without an `orderId`, and
  its orders time out and are cancelled.
- **So does deploying refunds.** Ledger, then payment, then order: a payment service that does not know `RefundPayment` dead-letters
  it. Refund nothing until every instance of the order service is new. An old one does not see that a refund is pending, and
  cancels the order when the stock is released.

## Alternatives considered

- **Choreography.** Fewer moving parts at first, but the sequence, the compensation and the timeouts end up
  scattered, and "what state is this order in" has no answer without joining three services' data.
- **A workflow engine (Temporal, Camunda).** The right tool when sagas multiply; for one, the state machine and a
  timeout scan are small enough to own, and this repository is about showing how they work.
- **Two-phase commit / distributed transactions.** Couples the services' availability and is not supported across
  PostgreSQL and Kafka.
- **Reserve stock before authorizing payment.** Equally valid; authorizing first fails fast on a declined card
  without touching stock, and both are holds that can be undone.
