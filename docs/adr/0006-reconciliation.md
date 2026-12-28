# ADR 0006: Reconcile orders, payments, the ledger and the provider from outside, and only judge what is at rest

Status: accepted

Implementation: [tools/reconciliation](../../tools/reconciliation/README.md).

## Context

An order, its payment, its ledger entry and the provider's capture are four records in four systems. The outbox, the
idempotent consumers, the saga and the idempotency keys are there to make them agree in the end. Nothing checks that they
do. A bug in one of those mechanisms, a change made by hand or a restored backup would go unnoticed until a customer
complains.

The difficulty is not comparing but comparing without false alarms. The four are not read at one instant, work is always
under way, and a check that cries wolf is soon ignored.

## Decision

**A separate program that reads the public APIs.** It shares no code or database with the services, so it does not repeat
their mistakes. It is run by hand or on a schedule, and it is not part of any request.

**It reports and never repairs.** Which side is right depends on the cause, and a repair can move money.

**A contradiction counts only if every record in it is at rest.** At rest means not changed since a grace period, 5 minutes
by default, before the run started. Otherwise it is reported as in flight. That covers events that are still on their way,
and records that changed or appeared while the tool was reading.

**A refund is a further state of the same records.** The payment becomes `REFUNDED`, its ledger entry says how much was
given back, and the provider counts its refunds. So the tool compares the same four, and judges what is at rest by the same
timestamps: the entry's `recordedAt` is the time of its latest change. A refunded payment was settled first, so it still
needs its entry and its one capture. Only whole payments are refunded, so an entry with less, more or nothing given back is a
disagreement. An undone order agrees with a refunded payment, because the money is back; a confirmed or unfinished one does not.

**The provider is read first, and a payment that is being asked about is not at rest.** What the provider holds has no
timestamp, so the payment's has to speak for both. Two things could make it lie. A capture or refund after the payments were
read would look like money moved for a payment long unchanged; reading the provider first rules that out. And a payment's row
changes only when the provider's answer is applied, so while an answer is lost and asked for again, the row looks old
although the money may have moved. The export's `updatedAt` is therefore the later of the payment's own and that of what
was last asked of the provider.

**The ledger compares its balances with its entries itself.** The tool cannot: a settlement that arrives between reading
one and the other makes them differ, and no timestamp on a balance says so. `GET /api/v1/ledger/balances/check` returns
both from one SQL statement, so from one snapshot. The tool draws the conclusion, and needs no grace period for it.

**An order that needs attention is not a disagreement.** The saga has already said that it needs a person. It is
listed, and does not change the exit code.

**A run that is not complete is not a success.** Exit code 0 means that everything at rest agrees, 1 that something does
not, and 2 that the tool could not find out. A source that cannot be reached, a refused token, a missing field and a status it does
not know all end the run with 2 and without a report: half the data proves nothing.

**The exports are pages by id.** Each page starts after the last id of the one before. Offsets would skip or repeat
records while others are inserted. A record inserted behind the cursor is missed, but it is newer than the start of the run,
and so is whatever refers to it. The tool echoes the last id and never compares ids, because PostgreSQL and Java do not
order UUIDs alike.

**Amounts are strings, compared by value.** `10.5` and `10.5000` are the same money, and neither is ever a floating-point number.

## Consequences

- **A real problem in a fresh record is reported one grace period late.** That is the price of no false alarms.
- **A payment the provider never answers for stays in flight for ever**, because it is asked about again and again. That is
  what it is; `payments_provider_oldest_pending_seconds` is the alarm for it.
- **The rule relies on the services' clocks.** They have to agree to within the grace period.
- **A delay longer than the grace period is a disagreement** until it is made up for.
- **The exports show everything to whoever may call them.** The tool has a scope of its own, `reconciliation:read`, so its token
  can read every order and payment but change none. `payments:operate` could until now only act on payments whose id the
  caller knew, and can now list them all.
- **Every run reads everything.** The paging uses the existing primary keys and the unique index on the ledger's payment id, so no
  migration was needed. The balance check adds up all entries.

## Alternatives considered

- **Reading the four databases directly.** One query could join them, but it would tie the tool to every schema, and the
  provider has no database to read. The records would still not be from one instant.
- **Reading twice and reporting what is wrong both times.** Needs no timestamps, but how long to wait in between is a guess, and a
  payment whose answer is lost again and again would still be a false alarm.
- **Comparing the ledger's entries, as exported, with `GET /balances`.** Needs no new route, but raises a false alarm
  whenever a settlement arrives in between.
- **Comparing continuously, from the events.** Finds problems sooner, but trusts the events, whose loss is one of the
  things to find.

## How it is verified

`ComparisonTest` has a case for every code, and for what must not raise one. `ReconciliationTest` runs the whole program over
HTTP, against sources that answer correctly, refuse, break off, repeat themselves or are not there, and against the provider simulator. In the
services, against a real PostgreSQL: paging, access and refused parameters; a payment whose settlement was asked for and not
answered; and balances that agree with their entries while settlements arrive.
