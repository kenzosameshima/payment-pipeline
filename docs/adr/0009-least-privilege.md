# ADR 0009: Give each service only the rights it needs

Status: accepted

## Context

HTTP requests are checked ([ADR 0004](0004-http-authentication.md)), but behind the API every service could do anything. Each
one logged in to its database as the owner, who is a superuser in the local stack, because it also ran the migrations. The
database refuses to change the ledger's journal and the histories of orders and payments, but the owner can turn that off. So
one hole in one service was enough to change what happened and hide it.

## Decision

**Migrations are a step of their own.** A container runs Flyway as the owner of the database before the service starts, and
ends. The service never sees that password. It logs in as another user, starts only when the step has succeeded, and has its own
Flyway turned off.

**The service's user reads and writes rows, and owns nothing.** It cannot create, change or drop a table, empty one with
`TRUNCATE`, or turn off a trigger. Two kinds of tables are closed further:

| Tables | The service may |
|--------|-----------------|
| Append-only: the journal, the prices, the operators' interventions, the refund requests | read and add |
| `*_status_changes`, `flyway_schema_history` | only read. A trigger with its owner's rights writes the histories |

**Rights are worked out after every migration.** [`database/afterMigrate.sql`](../../database/afterMigrate.sql) takes all rights back
and grants them again, for whatever tables there are then, so a new table needs no line of its own. An append-only table is
recognised by its trigger, whose function is called `refuse_..._change`, and a history by its name.

## Consequences

- **The two names above are a convention with consequences.** An append-only table with another trigger still refuses changes, but the
  service keeps the right to try.
- **A service that is started by itself still migrates,** as the owner, with the settings in its `application.yml`. That is for
  development and for the tests of one module. The local stack and the system tests use the restricted user.
- **The service still writes the data that changes.** Whoever has its user can set an order to `CONFIRMED`. They cannot do it
  without leaving a row that says it was done outside the service, unless they also say otherwise: the cause in the history is what
  the service says it is. The time and the statuses are not.
- **The passwords in `docker-compose.yml` are for development.** A deployment gets them from its secret store.
- **A migration has to work with the version that is still running,** because it runs before the service is replaced. That
  was so before, too.

## Alternatives considered

- **Flyway in the service with a second user** (`spring.flyway.user`). One container fewer, but the service still holds the owner's
  password, which is what this is about.
- **Row-level security.** Would limit which rows a service sees, but each service has a database of its own already.
- **A list of rights per table.** More exact, and forgotten with the next table.

## How it is verified

`DatabaseRightsIT` tries, as each service's user, to change tables, turn off triggers and rewrite the past. All other system tests
run the services as those users, so a right that is missing fails them.
