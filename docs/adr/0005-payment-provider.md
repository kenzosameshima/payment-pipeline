# ADR 0005: Record the intent, call the payment provider outside the transaction, ask until it answers

Status: accepted

## Context

Until now the payment service authorized and settled by changing its own row. A real one asks a payment provider over
the network, and that call cannot join the database transaction. Its worst failure is not a refusal but silence: the
provider took the money and the answer was lost. Treating that as a failure loses a payment that was taken; repeating it
carelessly takes the money twice.

## Decision

**Three steps, each committed by itself.**

1. *Intent.* The transaction that decides to ask writes a `provider_operations` row: what to ask, for which payment. An
   AuthorizePayment command, or an HTTP request with its idempotency record, commits together with it.
2. *Call.* A worker takes the row under a lease, counts the attempt, commits, and calls the provider with **no
   transaction open**. A slow provider holds no row lock and no database connection.
3. *Answer.* Another transaction records the result, moves the payment and writes its event. It applies only if the
   operation is still unanswered, so an answer that arrives twice counts once.

**The row's id is the idempotency key of every attempt.** Whatever happened to an earlier attempt, the provider does the
operation once and repeats its answer. This relies on the provider honouring the key, as payment providers do.

**No answer is never a refusal.** Only an explicit approval or refusal ends an operation. A timeout, a dropped
connection, a 5xx, and also a 4xx or an unreadable body are all "unknown", and the operation is asked again: after 0.5 s,
then twice as long each time, up to 30 s, without a limit. A process that dies during the call leaves the lease to run
out, and another worker asks again.

**One operation at a time per payment, in the order they were asked for.** A void of an authorization that has not been
answered waits for the answer, because that decides what there is to undo: a hold is released, a refusal leaves nothing
to void. An authorization that was never sent is cancelled without calling anyone.

**The state machine does not change.** A payment being authorized is `CREATED`, one being settled is `AUTHORIZED`. Its
events are published when the provider has answered, so consumers need no change.

**A refund is one more operation, not another mechanism.** It is asked for in the same three steps, once per payment and
always for the whole amount, so a lost answer neither loses a refund nor makes a second one. Only a `SETTLED` payment can be
refunded. While a capture has no answer nobody knows whether there is money to give back, so a refund is rejected and not
queued, and it can never overtake the capture. The payment stays `SETTLED` until the provider has answered, and also if it
refuses. Who asked, and why, is written to `payment_refund_requests` together with the intent.

**An amount over the limit of its currency is declined without asking.** The limit used to be one number, 10000, for every
currency, which is little in yen and three times as much in Kuwaiti dinars. Now each currency has its own, in the configuration.
**A currency without a limit is declined too:** nobody has said how much of it is too much, so no amount of it goes to the provider.
It is an ordinary decline and not an error, so the saga hears of it and rejects the order with the reason, before any stock is held.

**The provider is told who is asking.** Every call has an API key (`payments.provider.api-key`), and the simulator refuses whoever
does not have it with a `401`; only its health is public. The payment service refuses to start without a key unless
`payments.provider.allow-unauthenticated=true` is set (used only by module tests against an unauthenticated in-process simulator).
A `401` is one more "unknown": the key can be put right, and then the
operation is carried out. The client does not follow redirects, because it would take the key along. Reconciliation has the same
key in a setting of its own, and never sends the provider the token it shows to the services.

**HTTP requests wait, but not for ever.** Authorize, settle and refund call the provider inline and answer `200`. If there is no
answer the response is `202` with the payment as it was, and the worker carries on. A retry with the same key reports
the outcome.

## Consequences

- **An operation the provider never answers stays pending for ever.** That is deliberate, and it has to be watched:
  alert on `payments_provider_oldest_pending_seconds`.
- **The saga's timeouts now include the provider.** If it is down for longer than the payment timeout, the order is
  cancelled, and its void is answered when the provider is back. If the retries run out first, the order is in
  `NEEDS_ATTENTION` and resolves itself when the answer comes.
- **Payments authorized before this change have no authorization at the provider.** Their settlement is refused, and
  their orders are cancelled. Let orders in flight finish before deploying.
- **A refused refund is final here.** The same refusal is told every time it is asked for, and the provider is not asked
  again. The money can then only be given back at the provider itself.
- **Replace every instance before the first refund.** The version before refunds does not know the status `REFUNDED` or the
  operation `REFUND`, and fails when it reads one.
- **The provider here is a simulator** (`services/provider-simulator`). It moves no money and forgets everything,
  idempotency keys included, when it restarts. It must never be deployed as if it were a provider.
- **Faults on demand are off unless `SIMULATOR_FAULTS_ENABLED=true`,** also in the local stack: whoever may add one can keep every
  payment waiting. The system tests turn them on.
- **A wrong key looks like a provider that is down.** Nothing is declined, but nothing goes on either, so the same alert covers it.
- **The key in `docker-compose.yml`, `dev-provider-key`, is for development.** `PROVIDER_API_KEY` replaces it for both sides.

- **A new currency needs a limit before its first order.** Setting a price in a currency without one is not refused, because the
  order service does not know the limits; its orders are rejected.
- **The limits do not follow exchange rates.** They are round numbers that somebody has to look at again.

## Alternatives considered

- **One limit, converted at the day's rate.** One number to decide, but it needs a source of rates, and an answer for when there is
  none.
- **A default limit for the currencies without one.** It is the same mistake again: no number fits every currency.
- **Calling the provider inside the transaction.** Simplest, and wrong: a rollback after the call forgets money that
  moved, and a slow provider exhausts the connection pool.
- **Publishing the intent to Kafka and calling from a consumer.** Works, but blocks a partition while one payment is
  retried, and the row is needed anyway for the lease and the result.
- **Asking the provider for the state instead of repeating the request.** Needed when a provider has no idempotency
  keys; with them, repeating is the same question with a simpler answer. Reconciliation will need the query.

## How it is verified

`ProviderFailureTest` runs against a real PostgreSQL and the simulator over HTTP: a settlement whose answer is lost, a
process that dies between the call and its record, an answer applied twice, a provider that is down, refusals, voids that
cross an unanswered authorization or settlement, refunds whose answer is lost, that meet a capture or that are asked for
at the same time, workers running at the same time, and no transaction open in the call. `ProviderClientTest` covers the key, and
`ProviderSimulatorTest` what the simulator refuses: requests without the key, faults that are turned off, and bodies, amounts and
counts that are too large.
