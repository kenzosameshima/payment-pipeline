# provider-simulator

Stands in for an external payment provider, for development and tests. **It moves no money and keeps everything in
memory**, idempotency keys included, so a restart forgets it all. Never deploy it as a provider.

```bash
docker compose up --build provider-simulator     # http://localhost:8090
```

| Request | |
|---|---|
| `POST /v1/authorizations` `{"paymentId","amount","currency"}` | Holds the amount. An amount of exactly `402` is refused, like a declined card |
| `POST /v1/captures` `{"paymentId"}` | Takes the held amount |
| `POST /v1/refunds` `{"paymentId"}` | Gives the whole captured amount back, once; refused unless the payment is `CAPTURED`. `captures` stays 1 and `refunds` becomes 1 |
| `POST /v1/voids` `{"paymentId"}` | Releases the hold; refused if it was captured or refunded |
| `GET /v1/payments/{paymentId}` | What the provider holds, and how many times it did each thing |
| `GET /v1/payments?after=<id>&limit=<1..500>` | The same for all payments, ordered by id as text, strictly after the given one; an empty array is the end. For [reconciliation](../../tools/reconciliation/README.md) |
| `POST /simulator/faults` `{"fault","count"}` | Makes the next requests to `/v1` fail |

Every `POST` to `/v1` needs an `Idempotency-Key`. The same key returns the same answer; with a different body it is a `422`.
An answer is `{"result":"APPROVED","reference"}` or `{"result":"REFUSED","reason"}`, both with status 200.

| Fault | |
|---|---|
| `UNAVAILABLE` | Answers 503 and does nothing |
| `LOSE_RESPONSE` | Does what was asked, then drops the connection |

To see a charge survive a lost answer, start the stack, then run this and place an order. It still ends `CONFIRMED`,
with one capture:

```bash
curl -X POST localhost:8090/simulator/faults -d '{"fault":"LOSE_RESPONSE","count":3}'
```
