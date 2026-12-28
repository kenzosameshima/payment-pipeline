# ADR 0004: Verify a signed token on every HTTP request and deny what nobody allowed

Status: accepted

Implementation: the shared [http-security library](../../libs/http-security/README.md), used by every service with an HTTP
API.

## Context

Until now anybody who could reach a service could use it: place an order, settle a payment, set the stock, read every
order. Idempotency keys made it worse. A key was global, so a caller that guessed or repeated somebody else's key was
answered with somebody else's order or payment.

Each service has to answer three questions about a request: who sent it, may that caller do this kind of thing, and is
this particular order or payment its own. The first two are the same everywhere. The third is not.

## Decision

**Every service verifies the token itself.** Each one is an OAuth2 resource server: a request carries a JWT, and the
service checks its signature, issuer, audience and expiry locally. There is no gateway that the services trust to have
done it, so reaching a service from inside the network gains nothing, and no call to another system per request.

**A token must say who, for whom and until when.** Besides the signature the library requires the configured issuer, the
audience `payment-pipeline`, an expiry (Spring accepts a token without one, which could never be taken back) and a subject,
because orders and idempotency keys belong to the subject.

**Denied unless allowed.** A service lists the scopes each method and path needs, and everything else is refused, so a
forgotten rule closes a route instead of opening it. The list cannot make a route public. Only health is, because the
probes that ask for it have no token; the metrics need `metrics:read`.

| Scope | Allows |
|-------|--------|
| `orders:write` | Placing an order, reading prices |
| `orders:read` | Reading one's own orders |
| `orders:operate` | Reading any order, listing orders by status, exporting them all, retrying or resolving an order that needs attention, refunding a paid one and reading the history of an order |
| `prices:operate` | Setting what things cost |
| `payments:operate` | Authorizing, settling or refunding a payment that was made for no order, reading the history of a payment, exporting them all |
| `stock:read` | Reading stock |
| `stock:operate` | Reading and setting stock |
| `ledger:read` | Reading the balances and the entries |
| `reconciliation:read` | Exporting all orders and all payments, and nothing else |
| `metrics:read` | Scraping `/actuator/prometheus` of any service |

**No caller makes a payment.** Only the order saga does, by command, with the amount the order service worked out from its
prices. `POST /api/v1/payments` used to take the amount from whoever called it, with the scope `payments:write`. That could not
confirm an order, but it let one token have any number of payments authorized, each up to the limit, with no way to void them over
HTTP. Nothing in this repository used it, so the route and the scope are gone. Payments that were made that way can still be
authorized, settled and refunded, by operators only.

**An order belongs to the subject that placed it.** The owner is a column, written in the transaction that
creates the row. Somebody else's order answers `404`, the same as an id that does not exist: a `403` would
confirm that it does. An operator scope sees them all. Payments need no such rule, because only operators reach them.

**An idempotency key belongs to its caller.** Uniqueness is on (subject, key), so two callers can use the same key and each
gets its own result.

**What predates owners belongs to nobody.** The migrations add the owner as a nullable column and leave it null for
existing rows, because nothing recorded says whose they are. Only operators can reach those orders. Their
idempotency keys are refused with `409` for everybody: replaying one would show the result to whoever asks, and treating
the key as unused could charge a customer twice, if the request is a retry that was under way during the upgrade.

**Configuration that is missing stops the service.** Without a key, an issuer or an audience a service does not start.
The key comes from Spring Boot's own properties. The issuer does not: Spring Boot's `issuer-uri` makes it look the keys up
over the network and ignore a configured public key without a word, and when it does verify with a public key it does not
check the issuer. So the library has a property and a check of its own, and refuses to start with a combination in which
the key would be ignored.

**A refusal says no and nothing else.** `401` and `403` go through each service's own error handling, so clients see one
format per service. They do not say whether a token was expired, wrongly signed or for another audience, nor which scope
is missing.

**Local development needs no identity provider.** `scripts/dev-token.sh` makes a key pair on first use, in a directory git
and Docker builds ignore, and mints short-lived tokens with it. The compose stack mounts the public key only. Tests make
their key in memory and go through the same verification.

## Consequences

- **A token cannot be revoked.** It is valid until it expires, up to a minute longer for clock skew. Whoever issues them
  has to keep them short-lived. Checking with the issuer on every request would fix it at the price of depending on the
  issuer for every request.
- **An unknown path answers `403`, not `404`,** and a method a path does not have answers `403`, not `405`: the rules come
  first. That is the price of denying by default, and it also hides which paths exist.
- **A new endpoint does not work until it has a rule.** That is the intention, and a test finds it at once.
- **The identity provider matters when keys are fetched.** With a key set address, the keys are fetched when they are first
  needed and cached. While they cannot be fetched, requests answer `500` and not `401`, because the token may be fine.
- **Subjects must be stable and unique per caller.** If the issuer reuses a subject, the new holder inherits the orders. A
  second issuer would need the issuer in the ownership too, because subjects are unique only within one.
- **Kafka has its own rules.** Whoever may write to a command topic commands payments, and only the order service may; see
  [ADR 0009](0009-least-privilege.md). The saga's messages carry no caller: an order's payment has no owner, and only the order's commands move it.
- **A client that made payments over HTTP gets a `403`,** also with a token that still has `payments:write`. It places an order
  instead. A payment it made and never had authorized waits for an operator.
- **The owner is not in the events.** No consumer needs it.
- **Old and new versions cannot place orders or take payments side by side.** The migration replaces the constraint that the
  old version's `ON CONFLICT` names, so an old instance that is still running fails those requests with a `500` until it
  is replaced. Nothing is written twice or lost.

## Alternatives considered

- **Keeping payments over HTTP, with a limit per currency.** The caller would still choose the amount, up to the limit, and how many
  payments to make. It is what to come back to if a merchant outside this system ever has to charge something that is not an order.
- **Authentication at a gateway only.** One place to configure, but every service would trust its network, and ownership
  still has to be checked where the data is.
- **Opaque tokens checked with the issuer (introspection).** Revocable at once, but a network call per request and an
  issuer whose outage stops every service.
- **Roles instead of scopes.** A role says who somebody is, and every service would have to know what each role may do. A
  scope says what the token may do, and the issuer decides who gets it.
- **Annotations on the controllers.** They sit next to the code they protect, but a method without one is open unless
  something else denies it. One list per service can be read as a whole.
- **Giving existing rows a placeholder owner.** It would allow `NOT NULL`, but a placeholder is a subject that a token could
  carry one day. Null matches nobody.
- **An identity provider in the compose stack.** Closer to production, but a heavy container and a realm to maintain, for
  what a few lines of openssl do.

## How it is verified

Over real HTTP with real signatures, in the library: tokens that are unsigned, signed with another key, expired, without an
expiry, from another issuer, for another audience, or without a usable subject are refused; routes without a rule are
denied with every scope there is; and an application without a key, an issuer or an audience does not start. In each service,
against a real PostgreSQL: each operation's scope, somebody else's order answering exactly like an unknown one, no
payment made over HTTP whatever the token, one
key used by two callers, and both migrations applied to a database that already has rows.
