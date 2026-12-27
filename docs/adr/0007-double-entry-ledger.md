# ADR 0007: Keep the ledger as an immutable double-entry journal that the database itself guards

Status: accepted

## Context

The ledger had one row per settled payment and a running total per currency. That answers "how much was settled", and
nothing else. A refund would have to be a negative row or a change to the old one: the first makes "settled" and "refunded"
hard to tell apart, the second destroys what was there. And nothing but the service's own code kept a row from being changed.

This step replaces the ledger's insides before refunds exist. No message and no existing HTTP answer changes.

## Decision

**Every business fact is one entry with postings that add up to zero.** `journal_entries` says what happened to which
payment (`SETTLEMENT` or `REFUND`); `journal_postings` says what that does to the accounts. Money is never made
or lost in an entry, only moved, so the sum of all postings is zero per currency at any moment, and a mistake in a posting
rule shows without knowing what the amounts should have been.

**There are three accounts.**

| Account | Meaning | Settlement of 100 | Refund of 100 |
|---------|---------|------------------:|----------------------:|
| `PROVIDER_RECEIVABLE` | What the payment provider owes us | +100 | -100 |
| `SALES` | What was sold | -100 | |
| `REFUNDS` | What was given back. An account of its own (contra-revenue), so that sales stay visible | | +100 |

**An amount has a sign: a debit is positive, a credit negative.** With a separate side, every query would have to turn it into
a sign again, and one that forgot would be wrong without failing. With a sign, "balances" is `sum(amount) = 0`, and an
account's balance is its sum. The price is that `SALES` is normally negative, which an accountant would show without the sign.

**The database refuses what would break the books, whoever writes.** A bug, a script or a person at a prompt gets an error:

- An entry whose postings do not add up to zero, or that has none, cannot commit. The check is a deferred constraint trigger,
  because an entry and its postings are separate rows and are complete only at the end of the transaction.
- Entries and postings cannot be updated, deleted or truncated. A mistake is corrected by another entry.
- A posting cannot be added to an entry that is already written. This follows from the check, as an entry has one posting per
  account and none of zero: an entry of two accounts cannot take a third amount and still balance. **It holds for up to
  three accounts;** with a fourth, two more postings could balance each other, and this needs a rule of its own.
- A posting is in the currency of its entry (a foreign key over both columns).

**The running total stays, as a cached figure.** `balances` is still updated by an atomic increment in the transaction that
writes the entry. `total` is the balance of `PROVIDER_RECEIVABLE`, `entries` the number of journal entries. Reading it does
not add up the journal, and `/balances/check` compares the two.

**Exactly once, as before (ADR 0002).** The event id is claimed first. The unique key on payment and kind replaces the one on
`ledger_entries.payment_id` as the second guard: a payment is settled once, and that will not stand in the way of its refund.

**A refund is recorded even if its settlement is not there.** Events of one payment arrive in order, so this means that the
settlement was dead-lettered. The money went back all the same. Holding the refund up would need a place to wait and
someone to look at it; recording it makes the total right as soon as the settlement is republished, and reconciliation
reports the payment until then.

**The migration refuses books that already disagree.** V3 turns every settled payment into an entry, keeping its event id,
reference and times, drops the old table, and compares the result with the balances. If they differ, it fails and rolls back,
and the service does not start. As the conversion is one to one, a difference was there before: a bug, or a table changed
by hand. Converting anyway would delete the evidence, and taking either side as right would be a guess about money.
Reconciliation reports the same thing as `LEDGER_BALANCE_MISMATCH`, so it can be found and corrected before the deployment.

## Consequences

- **An older instance cannot run beside the new schema.** Its table is gone, so it would dead-letter every settlement after
  five retries. Stop all old instances first; the events wait in Kafka meanwhile. This rules out a rolling
  deployment for this one version. If it happens anyway, nothing is lost: publish the dead letters again.
- **There is no way back but a backup.** Take one before deploying.
- **The guard is against mistakes, not against the tables' owner.** Whoever may alter the tables can switch the triggers
  off, and the service's own database user can too, because it runs the migrations. A separate user for migrations would
  close that.
- **Three rows per settlement instead of one**, and one check for each of them at the commit.
- **`GET /accounts` and `/balances/check` add up the whole journal.** They are for audits, not for every request.
- **An account can be added, but not freely.** It takes a migration, see above.

## Alternatives considered

- **Refunds as negative rows in the old table.** Much smaller, but the total would be all there is: what was sold, what was
  given back and who owes what would have to be derived from conventions.
- **One row per entry with a debit account and a credit account.** Balances by construction and needs no trigger, but an entry
  can then only have two sides, so a provider's fee, which splits a settlement in three, would not fit.
- **Checking the balance in the service only.** Covers the service's own code, which is the part that has tests.
- **Taking away the right to update and delete.** Does not work here: the service owns its tables, and an owner can always
  grant the right to itself.
- **Keeping the old table and writing both for a while.** Allows a rolling deployment, but needs a second deployment to end it,
  and two sources of truth until then. A short stop of this consumer costs nothing, as nobody waits for the ledger.
- **Dropping the running total.** One truth less to keep, but reading a balance would add up every posting ever made.

## How it is verified

Against a real PostgreSQL. `JournalIntegrityTest` tries each of the refused statements. `JournalMigrationTest` converts a V2
database with data, refuses four kinds of disagreement and leaves the old tables as they were, and waits for a settlement
that is just being written. `LedgerServiceTest` checks after every test, also the concurrent and the failing ones, that all
postings add up to zero per currency and that the balances are those of the journal; `LedgerExportTest` does so while
settlements arrive.
