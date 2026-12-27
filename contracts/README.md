# Message contracts

One example file per message the services exchange over Kafka, in a folder named after the topic. Each service
keeps its own copy of the message shape, so producers and consumers are both tested against these files.

The ids and times are made up. Everything else is what the producer really writes: field names, types (money is a
string), and which optional fields are left out.

| Topic | Producer test | Consumer tests |
|-------|---------------|----------------|
| `payment.commands` | order: `ProducedCommandsContractTest` | payment: `ConsumedCommandsContractTest` |
| `inventory.commands` | order: `ProducedCommandsContractTest` | inventory: `ConsumedCommandsContractTest` |
| `payment.events` | payment: `ProducedEventsContractTest` | order and ledger: `ConsumedEventsContractTest` |
| `inventory.events` | inventory: `ProducedEventsContractTest` | order: `ConsumedEventsContractTest` |

## Changing a message

- **Only add.** Never remove or rename a field, change its type, or change what it means: messages already on the
  topic, and consumers not yet redeployed, still use the old shape.
- **Consumers first.** Deploy the consumers that accept the new shape before the producer that sends it.
- **A new optional field:** teach the consumers that need it, then the producer, and add it to the examples.
- **A new message or variant:** add `<topic>/<name>.json`. The tests of that topic fail until the producer test
  produces it and each consumer test says what it reads from it.

A new command type also needs the consumer deployed first, even though it only adds: a consumer dead-letters a
command it does not know.
