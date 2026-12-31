# Inventory Service

Holds stock per SKU and makes **all-or-nothing reservations** for orders. It is the stock step of the order
saga: it consumes `ReserveStock` and `ReleaseStock` commands from the order service, applies each exactly once,
and answers with an event the order service can act on. It owns its database (`inventory`, port 5434 locally).
Retries, dead letters, the outbox and the dedup record come from the shared
[messaging library](../../libs/messaging/README.md).

## Commands

Topic `inventory.commands`, **keyed by `orderId`** so the commands of one order are applied in the order they
were sent: a release can never overtake the reservation it undoes. Unknown fields are ignored.

| Command | Does | If it cannot |
|---------|------|--------------|
| `ReserveStock` (`orderId`, `items`: `[{sku, quantity}]`) | Holds every item: moves the quantities from available to reserved | Not enough stock for any item: **nothing** is held and `StockReservationFailed` says why. The order already has a reservation: nothing changes |
| `ReleaseStock` (`orderId`) | Gives back whatever the order holds | Nothing held: still answers, and leaves a tombstone. Already released: nothing changes, and `StockReleased` is sent again |

```json
{
  "commandId": "3f1d5a9e-6c0b-4b8e-9d57-6a1c2f0e8b44",
  "commandType": "ReserveStock",
  "orderId": "7b1c6e2a-9d3f-4e55-8f0a-1c2d3e4f5a6b",
  "items": [{ "sku": "WIDGET-1", "quantity": 3 }, { "sku": "GADGET-9", "quantity": 1 }]
}
```

A request that repeats a SKU is read as the sum of its lines. A message that is not JSON, lacks a field, has a
quantity outside 1 to 1,000,000, or names an unknown command type goes straight to `inventory.commands.DLT`. An
unknown type is an error here, not something to skip, because dropping it would leave the sender's saga waiting.

## Events

Topic `inventory.events`, **keyed by `orderId`**. Headers: `event-id` and `event-type`.

| Event | Emitted when |
|-------|--------------|
| `StockReserved` | the order's items are held (`items` lists them) |
| `StockReservationFailed` | there was not enough stock; `reason` names the short SKUs (cut at 500 characters), e.g. `Insufficient stock: B-2 (requested 5, available 1); C-9 (not stocked)` |
| `StockReleased` | the order's hold was given back, or there was nothing to give back: the acknowledgement of a `ReleaseStock` |

```json
{
  "eventId": "6c1f0e0a-7d1b-4a39-9a0e-2f4f7c1f5b11",
  "eventType": "StockReserved",
  "occurredAt": "2026-10-04T14:09:57.430897Z",
  "orderId": "7b1c6e2a-9d3f-4e55-8f0a-1c2d3e4f5a6b",
  "items": [{ "sku": "WIDGET-1", "quantity": 3 }]
}
```

## Guarantees

- **Never oversells.** The stock rows of every SKU in a reservation are locked in SKU order, checked together, and
  changed only if every line can be met. Two orders competing for the same stock cannot both win, and orders that
  touch the same SKUs in opposite orders cannot deadlock, because the lock order does not depend on the request
  order. `CHECK (available >= 0)` in the schema is the last line of defence: whatever the application does, the
  database refuses a negative level.
- **Exactly-once effect.** The command id is claimed in the transaction that applies it, so a redelivered command
  does nothing, 20 concurrent deliveries apply it once, and a failure after the claim releases it for the retry.
- **Atomic with its event.** The event is a row written in the same transaction as the stock change.
- **Compensation always answers.** A release is acknowledged even when there was nothing to release, because the
  saga that asked is waiting. It also records a tombstone (`reservations.status = RELEASED`), so a reservation
  request that reaches the service after its own cancellation finds the row and does nothing instead of holding
  stock for an order that no longer exists.
- **Idempotent by state, and a release always answers.** Reserving for an order that already has an answer changes
  nothing and is ignored: the sender does not retry a reservation, it compensates. A release is retried when the
  sender has not heard back, so releasing an order that is already released changes nothing and acknowledges again,
  letting a sender that missed the first answer converge instead of waiting for ever.

## Stock API

Reservations are made by commands, not over HTTP. The HTTP API is for looking at stock and restocking it.

| Request | Scope | Does |
|---------|-------|------|
| `GET /api/v1/stock` | `stock:read` or `stock:operate` | All stock levels |
| `GET /api/v1/stock/{sku}` | `stock:read` or `stock:operate` | One level, or 404 |
| `PUT /api/v1/stock/{sku}` with `{"available": 50}` | `stock:operate` | Sets the **free** quantity (creating the SKU if needed). Stock reserved for orders is left alone. 400 for a negative or missing quantity |
| `GET /api/v1/stock/{sku}/history` | `stock:operate` | Who set the free quantity, from what to what and when, oldest first, or 404 for a SKU that is not stocked |

Every request needs a token: `401` without one, `403` without the scope or for a route that has no rule. Tokens and their
configuration are described in the [http-security library](../../libs/http-security/README.md); the reasons are in
[ADR 0004](../../docs/adr/0004-http-authentication.md). The service does not start without a key and an issuer to verify tokens with.

```bash
TOKEN=$(scripts/dev-token.sh olga stock:operate)      # from the repository root, for the local stack only
curl -X PUT localhost:8082/api/v1/stock/WIDGET-1 -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"available": 50}'
# {"sku":"WIDGET-1","available":50,"reserved":0}
curl localhost:8082/api/v1/stock/WIDGET-1/history -H "Authorization: Bearer $TOKEN"
# [{"availableBefore":null,"availableAfter":50,"changedBy":"olga","changedAt":"2026-10-04T14:09:57.430897Z"}]
```

### Who set the stock

Every `PUT` adds a row to `stock_changes`, in the transaction that sets the quantity: if the row cannot be written, the
stock is not set. `changedBy` is the subject of the token, and `availableBefore` is null if the change created the SKU.

- **Rows are only ever added.** A trigger refuses `UPDATE`, `DELETE` and `TRUNCATE`, and the service's database user has no
  right to them either. The owner of the database could still remove the trigger.
- **Only restocking is in it.** Orders move the free quantity too; what they hold is in `reservations`. So one change's
  `availableBefore` need not be the `availableAfter` of the one before it.
- It starts with migration `V4`: stock set before that has no history.

## Operating it

`inventory_commands_total{outcome}`: `RESERVED`, `REJECTED`, `RELEASED`, `ALREADY_DONE`, `DUPLICATE`. A rising
`REJECTED` is stock running out, not a fault. From the library: `outbox_oldest_pending_age_seconds` (alert on this
one), `messaging_consumer_attempt_failures_total` and `messaging_consumer_dead_lettered_total` (a dead letter needs a
person; to reprocess one after fixing the cause, republish its body to `inventory.commands`).

Endpoints: `/actuator/health/liveness` and `/actuator/health/readiness` (public), `/actuator/prometheus` (needs a token with
the scope `metrics:read`).

## Running and testing

```bash
docker compose up --build inventory-service     # also starts its database and Redpanda
./mvnw -pl services/inventory-service test      # needs Docker
```

| Suite | What it proves |
|-------|----------------|
| `InventoryCommandParserTest` | What is accepted and rejected: unknown types, bad quantities, repeated SKUs summed, too many items |
| `InventoryCommandHandlerTest` | Real PostgreSQL: reservation, all-or-nothing refusal, unknown SKU, redelivery, 20 concurrent deliveries, claim released after a failure, release and its tombstone, **30 orders competing for 10 units reserve exactly 10**, 40 orders in opposite item orders do not deadlock, and the schema refusing a negative level |
| `InventoryCommandConsumerTest` | Real PostgreSQL and Redpanda: commands in, events out; a redelivered command produces no more events; malformed and unknown commands are dead-lettered while later ones still run |
| `StockControllerTest` | Setting, reading and listing stock; restocking keeps what is reserved; validation; who may read and set stock, a route without a rule, no start without a key |
| `StockHistoryTest` | Every change is kept with who made it, also when several are made at once; what is written cannot be changed or removed; stock is not set if that cannot be recorded; only operators read it |

Removing the row lock makes exactly the two contention tests fail (one on the database's own `CHECK`, one on a real
deadlock), which is how those tests were shown to be able to fail.
