# provider-simulator

Stands in for an external payment provider, for development and tests. **It moves no money and keeps everything in
memory**, idempotency keys included, so a restart forgets it all. Never deploy it as a provider.

```bash
docker compose up --build provider-simulator     # http://localhost:8090
```

Every request but `GET /health` needs the API key, as `Authorization: Bearer <key>`; without it the answer is a `401`.

| Setting | Default | |
|---|---|---|
| `PROVIDER_API_KEY` | none, required | The key. It does not start without one. In `docker-compose.yml` it is `dev-provider-key` unless the variable is set, and the payment service gets the same one |
| `SIMULATOR_FAULTS_ENABLED` | `false` | Only `true` lets `POST /simulator/faults` in; otherwise it is a `404` |
| `PORT` | `8090` | |

A request body has at most 64 KiB (`413`). An amount is a number above 0 with at most 15 digits before the point and 4 after it,
without an exponent; a currency is three capital letters; a payment id and an `Idempotency-Key` have at most 128 characters and no
control characters. Anything else is a `400` and leaves nothing behind.

| Request | |
|---|---|
| `POST /v1/authorizations` `{"paymentId","amount","currency"}` | Holds the amount. An amount of exactly `402` is refused, like a declined card |
| `POST /v1/captures` `{"paymentId"}` | Takes the held amount |
| `POST /v1/refunds` `{"paymentId"}` | Gives the whole captured amount back, once; refused unless the payment is `CAPTURED`. `captures` stays 1 and `refunds` becomes 1 |
| `POST /v1/voids` `{"paymentId"}` | Releases the hold; refused if it was captured or refunded |
| `GET /v1/payments/{paymentId}` | What the provider holds, and how many times it did each thing |
| `GET /v1/payments?after=<id>&limit=<1..500>` | The same for all payments, ordered by id as text, strictly after the given one; an empty array is the end. For [reconciliation](../../tools/reconciliation/README.md) |
| `POST /simulator/faults` `{"fault","count"}` | Makes the next `count` requests to `/v1` fail: 1 unless given, at most 1000 at once and 10000 waiting. Turned off by default |

Every `POST` to `/v1` needs an `Idempotency-Key`. The same key returns the same answer; with a different body it is a `422`.
An answer is `{"result":"APPROVED","reference"}` or `{"result":"REFUSED","reason"}`, both with status 200.

| Fault | |
|---|---|
| `UNAVAILABLE` | Answers 503 and does nothing |
| `LOSE_RESPONSE` | Does what was asked, then drops the connection |

To see a charge survive a lost answer, start the stack with faults turned on, then run this and place an order. It still ends
`CONFIRMED`, with one capture:

```bash
SIMULATOR_FAULTS_ENABLED=true docker compose up --build
curl -X POST localhost:8090/simulator/faults -H "Authorization: Bearer ${PROVIDER_API_KEY:-dev-provider-key}" -d '{"fault":"LOSE_RESPONSE","count":3}'
```
