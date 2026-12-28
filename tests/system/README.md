# System tests

These tests run the real services together, break something on purpose, and check that every service still tells the same
story. Each service runs from its packaged jar in its own JVM, with its own PostgreSQL; there is one Redpanda broker and
the [provider simulator](../../services/provider-simulator/README.md). The saga keeps its default timeouts.

## Running them

Docker must be running. `./mvnw verify` runs them after packaging the services; `./mvnw test` does not. They take about
four minutes. Run these from the repository root:

```bash
# only the system tests
./mvnw verify -pl tests/system -am -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false

# one class, or one test
./mvnw verify -pl tests/system -am -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=BrokerOutageIT
./mvnw verify -pl tests/system -am -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='ServiceCrashIT#ordersSurvive*'
```

`-Dtest=none` skips the other modules' tests. `-DskipTests` would skip these too. In an IDE, package the services first.

Every service logs to `target/service-logs/<service>.log`, with a line where each test begins and where the service was
started or killed. When a test fails, the end of each log is printed as well.

## What is broken, and why the state stays consistent

| Test | What happens | Why it holds |
|---|---|---|
| `OrderOutcomesIT` | Nothing breaks. An order is paid, a card is refused (amount `402`), stock is missing | The saga undoes the steps already taken |
| `ServiceCrashIT` (payment) | The provider has captured payments, their answers are lost, and the payment service is killed before it knows. More orders arrive while it is down. All end `CONFIRMED` | The intent was committed before the call, and asking again with the same idempotency key does not charge again. A dead consumer loses its partitions after 10 s, within the saga's 30 s |
| `ServiceCrashIT` (order) | The order service is killed with orders halfway | The saga's state, its deadlines and the commands to send are in the database |
| `BrokerOutageIT` | The broker is killed, orders keep being accepted, and it returns after a publish has failed | Messages wait in the outbox. What is published twice is applied once |
| `DatabaseOutageIT` | The payment database is killed until a command has failed 6 times, which would dead-letter it for any other reason | A database outage is retried without a limit. Orders that waited longer than the saga does are cancelled, and their late authorization is voided or ignored |
| `DuplicateMessagesIT` | Every command and event of three finished orders is published again, and the requests are sent again | Each message's id is recorded with its effect. The services publish nothing in response |
| `DeadLetterReprocessingIT` | A column of the ledger is renamed under it, so a settlement is dead-lettered. The column is put back and the dead letter is published to its topic again, twice | The failed attempts left no trace, so the first one is applied. The second is a duplicate |
| `RefundIT` (return) | Nothing breaks. An operator refunds a confirmed order | The refund and the release of the stock are steps of the same saga |
| `RefundIT` (crash) | The provider has refunded payments, their answers are lost, and the payment service is killed before it knows | As for a capture: the intent is committed first, and asking again with the same key does not refund again |
| `RefundIT` (cancelled) | The payment service dies after a capture nobody heard of, and an operator cancels the order while it is down. The void is refused, and the operator refunds the order | The order is not closed before the payment service has answered, and the saga remembers that the money was taken |
| `DatabaseRightsIT` | Each service's database user tries to change tables, turn off triggers and rewrite the past | It owns nothing. See [ADR 0009](../../docs/adr/0009-least-privilege.md) |
| `BrokerRightsIT` | Each service's broker user tries to write, read and manage what is not its own, and somebody comes without a login, without encryption, or without trusting the certificate | The broker refuses whatever `kafka/setup.sh` does not allow, and speaks only TLS |
| `TraceIT` | Answers of the provider are lost, so calls are made again | Every message and provider operation of an order stores the same trace |
| `ReconciliationIT` | A ledger entry is moved to a payment nobody knows, then put back | The [reconciliation](../../tools/reconciliation/README.md) reports the lost settlement and the entry without a payment |

Every test ends with the same check (`Orders.assertConsistent`). It first waits until no message is unhandled, no outbox
has anything to publish and the provider owes no answer. Then:

- every order is `CONFIRMED`, `CANCELLED` or `REJECTED`;
- a `CONFIRMED` order has one capture at the provider, one `SETTLED` payment and one ledger entry of its amount;
- a refunded order is `CANCELLED`, with one capture and one refund at the provider, a `REFUNDED` payment, and two ledger
  entries that cancel out;
- any other order has no capture, no hold left at the provider and no ledger entry;
- the reserved stock is what the `CONFIRMED` orders asked for;
- the ledger's totals are the sums of its entries;
- there are no dead letters except the one a test meant to cause;
- the reconciliation, run with no grace period over everything all tests have done so far, finds nothing.

## How it differs from docker-compose.yml

- The payment service waits 1 s for a database connection instead of 30 s, so that it uses up its attempts during a short
  outage.

The services also see the environment the tests run in. That is a quick way to try a setting: with
`SPRING_KAFKA_CONSUMER_PROPERTIES_SESSION_TIMEOUT_MS=45000`, Kafka's default, the payment crash cancels orders and its
test fails.

Nothing is left behind. Testcontainers removes the containers, and a small helper process (`Reaper`) kills the services if
the tests' JVM is itself killed.
