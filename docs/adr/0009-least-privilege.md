# ADR 0009: Give each service only the rights it needs

Status: accepted

## Context

HTTP requests are checked ([ADR 0004](0004-http-authentication.md)), but behind the API every service could do anything. Each
one logged in to its database as the owner, who is a superuser in the local stack, because it also ran the migrations. The
database refuses to change the ledger's journal and the histories of orders and payments, but the owner can turn that off. So
one hole in one service was enough to change what happened and hide it.

The broker asked nobody who they were. Whoever reached it could command a payment, or say that one had been made.

## Decision

**Migrations are a step of their own.** A container runs Flyway as the owner of the database before the service starts, and
ends. The service never sees that password. It logs in as another user, starts only when the step has succeeded, and has its own
Flyway turned off.

**The service's user reads, adds and changes rows, and owns nothing.** It cannot create, change or drop a table, empty one with
`TRUNCATE`, or turn off a trigger. Some tables are closed further:

| Tables | The service may |
|--------|-----------------|
| Append-only: the journal, the prices, the order items, the operators' interventions, the refund requests, the stock changes | read and add |
| `*_status_changes`, `flyway_schema_history` | only read. A trigger with its owner's rights writes the histories |
| `orders`, `payments` | read, add, and change only the columns that change. Not what is settled when the row is made: its id, owner, amount, currency and time, an order's idempotency key and fingerprint, a payment's order and merchant reference |

It deletes only from `outbox_events` and `processed_events`, whose rows expire.

**Rights are worked out after every migration.** [`database/afterMigrate.sql`](../../database/afterMigrate.sql) takes all rights back
and grants them again, for whatever tables there are then, so a new table needs no line of its own, unless its rows expire or some
of its columns must not change. An append-only table is
recognised by its trigger, whose function is called `refuse_..._change`, and a history by its name.

**Everybody logs in to the broker, as themselves.** Each service has a user (SASL, SCRAM-SHA-256), and what is not allowed is
refused. [`kafka/setup.sh`](../../kafka/setup.sh) is the whole list:

| User | Writes | Reads, as its own group |
|------|--------|-------------------------|
| `order-service` | `payment.commands`, `inventory.commands` | `payment.events`, `inventory.events` |
| `payment-service` | `payment.events` | `payment.commands` |
| `inventory-service` | `inventory.events` | `inventory.commands` |
| `ledger-service` | | `payment.events` |
| `operator`, for the console | Every topic | Every topic and group |

A service also writes the `.DLT` of each topic it reads. So only the order service can command, and only the payment service can
say that money moved. A step of its own makes the topics, users and permissions before the services start. Topics no longer
make themselves, so a misspelt name is an error.

**By default a service knows no database.** Its `application.yml` has no address, user or password, and Flyway is turned off. If the
settings are forgotten it does not start, instead of logging in as the owner and migrating whatever it reaches. The profile `local`
has them, for running one service by itself on a development machine.

**The containers of our own programs can do little.** They run as an unprivileged user without any capability, cannot gain one, and
cannot write to their own files. Only `/tmp` is writable, in memory. It allows programs to be run, because Kafka's codecs unpack
their native libraries there.

**The ports of the local stack are open to the local machine only,** because its passwords are in the repository.

## Consequences

- **How a trigger or a history is named decides the rights to its table.** An append-only table with another trigger still refuses changes, but the
  service keeps the right to try.
- **A service that is started by itself needs `SPRING_PROFILES_ACTIVE=local`.** Then it still migrates, as the owner, with the settings in
  its `application-local.yml`. The tests of one module turn Flyway on for their own empty database. The local stack and the system
  tests use the restricted user. The profile is in the jar, so a deployment must not turn it on.
- **A forgotten broker address does not stop a service.** Kafka's client then looks for one on `localhost:9092`, and goes on looking.
- **What makes the token for Prometheus starts as root,** with five capabilities, because on Linux only the owner of the private key can
  read it. It hands a copy to an unprivileged user and goes on as that user, without any. Only its init process stays root, to pass
  on the signal to stop. It reads a new key pair when it is started again, no longer by itself.
- **The service still writes the data that changes.** Whoever has its user can set an order to `CONFIRMED`. They cannot do it
  without leaving a row that says it was done outside the service, unless they also say otherwise: the cause in the history is what
  the service says it is. The time and the statuses are not.
- **The passwords in `docker-compose.yml` are for development.** A deployment gets them from its secret store.
- **A migration has to work with the version that is still running,** because it runs before the service is replaced. That
  was so before, too.
- **The rights to the columns of `payments` are an exception: stop every old instance of the payment service first,** as for V3 of the
  [ledger](../../services/ledger-service/README.md). An old one names the amount, currency, merchant reference and creation time in
  every update, although they stay the same, and PostgreSQL refuses that without the right to them. The rights change in the migration
  step, before the new service starts, so no payment could be authorized or settled until then.
- **The operator can write to every topic,** because publishing a dead letter again is their work. The console itself asks for no
  login.
- **Traffic to the broker is encrypted, and its clients check who it is.** Both listeners and the admin API, through which `rpk`
  sends the passwords of new users, speak only TLS, and a client compares the name in the certificate with the one it connected to.
  The broker does not ask a client for a certificate: SCRAM says who that is. [`scripts/dev-certs.sh`](../../scripts/dev-certs.sh)
  makes the certificate and its authority on each machine, and throws the authority's key away. A deployment brings its own, and
  changes only settings.
- **The local certificate lasts a year.** After that no service can reach the broker until the script has made a new one.
- **The rest of the local stack is not encrypted:** the databases, the HTTP APIs, and the console's page. The
  broker's schema registry and HTTP proxy, which nothing uses, have no TLS settings and do not answer.
- **`kafka/setup.sh` adds and never takes away.** A permission that is removed from it has to be removed from a running broker too.
- **`payment.events.DLT` has two writers,** the order service and the ledger. A dead letter's headers say which group gave up.

## Alternatives considered

- **Signed messages.** Would prove who wrote a message even to somebody who does not trust the broker. Here everybody does, and
  keys and their rotation are much to carry.
- **Flyway in the service with a second user** (`spring.flyway.user`). One container fewer, but the service still holds the owner's
  password, which is what this is about.
- **Row-level security.** Would limit which rows a service sees, but each service has a database of its own already.
- **A list of rights per table.** More exact, and forgotten with the next table.

## How it is verified

`DatabaseRightsIT` tries, as each service's user, to change tables, turn off triggers and rewrite the past. `BrokerRightsIT` tries to
write, read and manage what belongs to others, and to connect without encryption or without trusting the broker's certificate. All other
system tests run the services as those users and over TLS, so a right that is missing fails them. `DefaultProfileTest` starts a service
without settings and reads those of all four. No test covers the containers' restrictions.
