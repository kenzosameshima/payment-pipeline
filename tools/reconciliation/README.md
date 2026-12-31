# reconciliation

Compares what the order service, the payment service, the ledger and the payment provider hold, and reports every
disagreement. It only reads. The reasons behind it are in [ADR 0006](../../docs/adr/0006-reconciliation.md).

## Running it

Against the local stack (`docker compose up`), from the repository root:

```bash
./mvnw -q -pl tools/reconciliation -am package -DskipTests

export RECONCILIATION_ORDERS_URL=http://localhost:8083
export RECONCILIATION_PAYMENTS_URL=http://localhost:8080
export RECONCILIATION_LEDGER_URL=http://localhost:8081
export RECONCILIATION_PROVIDER_URL=http://localhost:8090
export RECONCILIATION_PROVIDER_API_KEY=dev-provider-key      # or what PROVIDER_API_KEY was when the stack was started
export RECONCILIATION_TOKEN=$(scripts/dev-token.sh reconciliation reconciliation:read ledger:read)

java -jar tools/reconciliation/target/reconciliation-*-exec.jar
echo $?
```

```
DISAGREEMENT SETTLED_NOT_IN_LEDGER order=7b1c... payment=da2e...: The payment is SETTLED, but the ledger has no entry for it.
IN_FLIGHT CAPTURED_NOT_SETTLED order=90aa... payment=11f0...: The payment is AUTHORIZED, but the provider has it as CAPTURED.
NEEDS_ATTENTION ORDER_NEEDS_ATTENTION order=c0de... payment=5b77...: The saga has given up on the order; its payment is AUTHORIZED.
Compared 120 orders, 124 payments, 98 ledger entries, 2 balances and 119 payments at the provider: 1 disagreements, 1 in flight, 1 orders need a person.
```

| Setting | Default | Meaning |
|---------|---------|---------|
| `RECONCILIATION_ORDERS_URL`, `_PAYMENTS_URL`, `_LEDGER_URL`, `_PROVIDER_URL` | none, required | Where to read. There are no defaults, so that a forgotten one cannot compare two environments |
| `RECONCILIATION_TOKEN` | none, required | A token with `reconciliation:read` and `ledger:read`, which can change nothing. It is never printed, and not sent to the provider. It has to stay valid for the whole run |
| `RECONCILIATION_PROVIDER_API_KEY` | none | What the provider wants to see before it answers. It is never printed, and sent to the provider only. Without it, no key is sent |
| `RECONCILIATION_GRACE_PERIOD` | `PT5M` | How long before the start of the run a record must have changed to count as at rest (ISO 8601 duration) |

| Exit code | Meaning |
|-----------|---------|
| `0` | Everything at rest agrees. There may still be lines `IN_FLIGHT` and `NEEDS_ATTENTION` |
| `1` | There are disagreements |
| `2` | It could not run: a setting is missing, a source did not answer, refused the token or the key, or returned something that is not as agreed. The reason is on standard error, and nothing is known about the data |

Java itself also exits with `1` if it cannot find or start the jar. A run that took place ends with the line `Compared ...`.

## Lines

- `DISAGREEMENT`: the records contradict each other, and none of them has changed since the grace period began.
- `IN_FLIGHT`: they contradict each other, but one of them changed later than that. The others may not have heard yet, or were
  read before it changed. Run it again after the grace period. Something that is in flight every time is worth a look too: a
  payment the provider never answers for is asked about again and again, and so never comes to rest
  (`payments_provider_oldest_pending_seconds` shows it).
- `NEEDS_ATTENTION`: the saga has handed the order to a person. The tool does not compare such an order with its payment.
  The payment itself is still compared with the ledger and the provider.

## Codes

Codes are stable. The tool never repairs anything, because which side is right depends on the cause.

| Code | Meaning | What to do |
|------|---------|------------|
| `ORDER_CONFIRMED_NOT_SETTLED` | A `CONFIRMED` order has no payment, or one that is not `SETTLED`, also because it was `REFUNDED` | Do not ship. Compare with the provider, and find out who confirmed or refunded it |
| `ORDER_AMOUNT_MISMATCH` | A `CONFIRMED` order was paid with another amount or currency | Refund or collect the difference |
| `ORDER_PAYMENT_MISMATCH` | The order names another payment than the one made for it, one that does not exist, or, although `CONFIRMED`, none | Find out which payment is the order's; the other may have to be refunded |
| `ORDER_UNDONE_BUT_SETTLED` | A `CANCELLED` or `REJECTED` order was paid, and the money not given back | Refund the payment |
| `ORDER_UNDONE_BUT_HELD` | A `CANCELLED` or `REJECTED` order has a payment that is still `AUTHORIZED` | Void the payment, so the customer gets the hold back |
| `ORDER_UNFINISHED_BUT_SETTLED` | The payment is `SETTLED` or `REFUNDED`, but its order is still waiting or being cancelled | Look for `PaymentSettled` or `PaymentRefunded` in the outbox and in the order service's dead letters. A `SETTLED` payment of a `CANCELLING` order may be waiting for its refund: find out why it has not happened |
| `SETTLED_FOR_UNKNOWN_ORDER` | A `SETTLED` or `REFUNDED` payment is for an order the order service does not have | Look for lost orders, for example after restoring a backup. Otherwise refund it, if that has not happened |
| `SETTLED_NOT_IN_LEDGER` | A `SETTLED` or `REFUNDED` payment has no ledger entry | Look at the ledger's consumer lag and at `payment.events.DLT`; republish the events |
| `LEDGER_AMOUNT_MISMATCH` | The entry has another amount or currency than the payment | Compare with the provider; correct the wrong side |
| `LEDGER_ENTRY_NOT_SETTLED` | The ledger has an entry for a payment that is unknown, or neither `SETTLED` nor `REFUNDED` | Compare with the provider; the ledger may count money that was never taken |
| `REFUND_NOT_IN_LEDGER` | The entry of a `REFUNDED` payment has nothing refunded | Look at the ledger's consumer lag and at `payment.events.DLT`; republish `PaymentRefunded` |
| `LEDGER_REFUND_MISMATCH` | The entry of a `REFUNDED` payment has another amount refunded than the payment's | Only whole payments are refunded: compare with the provider; correct the entry |
| `LEDGER_REFUND_NOT_REFUNDED` | The entry of a `SETTLED` payment has money refunded | Ask the provider. If it gave the money back, the payment service is behind; if not, correct the entry |
| `LEDGER_BALANCE_MISMATCH` | A balance differs from its entries, net of refunds, in total or in number | Rebuild the balance from the entries, and find out who changed either by hand |
| `SETTLED_NOT_CAPTURED` | `SETTLED` here, but not `CAPTURED` at the provider or not known there; or `SETTLED` or `REFUNDED` and never captured | The money was never taken: check with the provider before shipping or refunding |
| `CAPTURED_NOT_SETTLED` | `CAPTURED` at the provider, but not `SETTLED` here | The money was taken: refund it or settle the payment |
| `CAPTURED_MORE_THAN_ONCE` | The provider took the money more than once | Refund the surplus |
| `NOT_REFUNDED_AT_PROVIDER` | `REFUNDED` here, but not `REFUNDED` at the provider, not known there, or never refunded by it | The money was not given back: refund it at the provider |
| `REFUNDED_ONLY_AT_PROVIDER` | `REFUNDED` at the provider, but not here | The money was given back: do not ship. Find the refund that was not recorded, or who made it at the provider |
| `REFUNDED_MORE_THAN_ONCE` | The provider gave the money back more than once | Recover the surplus |
| `STILL_HELD_AT_PROVIDER` | The provider holds money for a payment that is `CREATED`, `DECLINED` or `VOIDED` here | Release it at the provider |
| `NOT_HELD_AT_PROVIDER` | `AUTHORIZED` here, but the provider holds nothing | Settling it will be refused: void it |
| `PROVIDER_AMOUNT_MISMATCH` | The provider has another amount or currency | Correct it at the provider, or refund the difference |
| `UNKNOWN_PAYMENT_AT_PROVIDER` | The provider has a payment the payment service does not know | Look for lost payments, or for somebody else using the account |
| `ORDER_NEEDS_ATTENTION` | Not a disagreement: the order is waiting for a person | Its `failureReason` in the order service says why |

These are not reported, because they are as intended: a `DECLINED` payment the provider does not know (over the limit, it was
never asked) or only knows as `NONE` (it refused); a `VOIDED` one it does not know (voided before it was asked); an undone
order that names no payment, or has none (it was given up before it heard of one); a `CANCELLED` or `REJECTED` order whose
payment is `REFUNDED` (the money is back); the ledger entry of a `REFUNDED` payment, with all of it refunded; and a payment
without an order (made over HTTP, when the payment service still allowed that).

## Limits

- **The clocks have to agree** to within the grace period. A service whose clock is further behind makes fresh records look
  at rest.
- **A delay longer than the grace period is reported.** If Kafka has been down for ten minutes, the ledger really does lack
  the payments settled since. Those disagreements go away by themselves; run it again. For the same reason the grace period has to be longer
  than the saga's timeouts.
- **A problem in a fresh record is reported late**, as `IN_FLIGHT` and with exit code 0 until the record has come to rest.
- **The simulator forgets everything when it restarts.** After that, every `SETTLED` payment is `SETTLED_NOT_CAPTURED`, and
  every `REFUNDED` one `NOT_REFUNDED_AT_PROVIDER`. The former also goes for payments settled before there was a provider.
- **It reads everything, into memory**, and the ledger adds up all its entries. That suits this pipeline; a large one would
  reconcile by period.
- **Stock is not compared**, and an error that all sources share is invisible.

## Testing

```bash
./mvnw -pl tools/reconciliation -am test -Dtest='ComparisonTest,ReconciliationTest' -Dsurefire.failIfNoSpecifiedTests=false
```

| Suite | What it proves |
|-------|----------------|
| `ComparisonTest` | Every code, what must not raise one, and what is in flight |
| `ReconciliationTest` | The whole program over real HTTP: exit codes, paging, refused, unreachable and malformed sources, settings, and the provider simulator itself |
