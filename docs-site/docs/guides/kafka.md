---
title: Kafka events
---

# Kafka events

marlin-kafka publishes events to Kafka and consumes them. Here are the parts:

- **An event** is a record that names its topic.
- **`Events.publish`** sends one.
- **A `@Consumer` method** takes one as a parameter. The build checks every consumer against its
  event type.

Each failing event is retried, then set aside on a dead-letter topic, so it never blocks the
events behind it.

```bash
marlin add kafka
```

`marlin add kafka` adds the dependency and `marlin.kafka.bootstrap-servers`, which reads
`KAFKA_BOOTSTRAP_SERVERS` and defaults to `localhost:9092`. It also writes `kafka/KafkaModule`,
which provides `Events`. When the app uses Postgres, the module gets an
[outbox](#inside-a-transaction-the-outbox) and the `marlin_outbox` migration, so events can be
published inside transactions.

## Events

An event is a record with `@Event("topic")`:

```java
@Event("orders.placed")
public record OrderPlaced(@Key UUID orderId, @NotBlank String customerId, BigDecimal total) {
}
```

`marlin g event order-placed -p orders` writes one. `--topic` sets the topic; by default it's the
name with dots, `order.placed`.

- **The record is the topic's payload type.** A topic carries one type, and two `@Event` types
  with the same topic fail the build. Apps that consume the topic use the same record: share it in
  a library, or copy it.
- **`@Key` picks the Kafka key.** Kafka sends events with the same key to the same partition, and
  consumers get them in the order they were published. Make the key the id of what the event is
  about. It can be a `String`, `UUID`, number or enum. Without `@Key`, events have no key and are
  spread across partitions.
- **Payloads are JSON,** written like HTTP bodies. The validation annotations (`@NotBlank`,
  `@Size` and so on) are checked when an event is published, and again when it's consumed.

### Several types on one topic

When the order of different kinds of event matters, such as an order being placed and then
cancelled, put them on one topic as records of a sealed interface:

```java
@Event("orders")
public sealed interface OrderEvent permits OrderEvent.Placed, OrderEvent.Cancelled {

    record Placed(@Key UUID orderId, BigDecimal total) implements OrderEvent {
    }

    record Cancelled(@Key UUID orderId, String reason) implements OrderEvent {
    }
}
```

Each message carries the record's name in a `marlin-type` header. Consumers take `OrderEvent` and
switch on it.

## Publishing

Inject `Events` and publish:

```java
public class OrdersService {

    private final Events events;

    public OrdersService(Events events) {
        this.events = events;
    }

    public Order place(Order order) {
        // ... save the order
        events.publish(new OrderPlaced(order.id(), order.customerId(), order.total()));
        return order;
    }
}
```

`publish` returns once Kafka has acknowledged the event. It throws `EventPublishException` when
Kafka doesn't take it within `marlin.kafka.send-timeout` (30 s). The producer uses `acks=all` and
idempotence, so a retry inside the client doesn't write the event twice.

When the request has a tenant, it's sent in a `marlin-tenant` header. The consumer then runs for
that tenant, so tenant-scoped repositories see the right rows.

### Inside a transaction: the outbox

An event published inside a transaction should go out only if the transaction commits. Otherwise
consumers hear about an order that was never saved. On Postgres, `KafkaModule` gives Kafka an
outbox for this:

```java
@Provides
static DatabaseOutbox outbox(Db db) {
    return new DatabaseOutbox(db);
}

@Provides
static Events events(Config config, DatabaseOutbox outbox) {
    return Kafka.builder().fromConfig(config).outbox(outbox).build();
}
```

- **Inside a transaction,** such as in a `@Transactional` method, `publish` writes the event to
  the `marlin_outbox` table in that transaction and returns. A rollback discards it with
  everything else.
- **After the commit,** a relay sends it. A commit on this instance wakes the relay at once.
  Otherwise the relay looks every 500 ms, so it also picks up events other instances wrote.
- **One instance relays at a time.** It holds a Postgres advisory lock while it sends a batch, in
  the order the events were written, then deletes what Kafka acknowledged. When that instance
  stops, another takes over with the next batch.
- **Delivery is at least once.** An instance that dies after Kafka took a batch but before it
  deleted the rows sends them again, so consumers must handle duplicates, as they already do.
- **Outside a transaction,** `publish` sends at once, as without an outbox.

Without an outbox, publishing inside a transaction fails and says how to add one. The event would
go out even if the transaction rolled back.

#### When Kafka doesn't take an event

- **Kafka is down or slow.** Events stay in the outbox, and the relay tries again after
  `marlin.kafka.retry-backoff`, doubling up to `retry-backoff-max`. The order holds, and the app
  keeps serving requests.
- **Kafka will never take it** (it's larger than the broker allows, the topic name is invalid, or
  the app isn't authorized). The event is parked with the error, logged at error level, and the
  relay goes on with the rest. Inject `DatabaseOutbox` to deal with parked events:

```java
for (Outbox.Entry e : outbox.parked(50)) {
    log.warn("event {} for {} was parked: {}", e.id(), e.topic(), e.error());
}
outbox.retry(id);    // send it again, such as after raising the topic's size limit
outbox.remove(id);   // or drop it
```

## Consuming

Put `@Consumer` on a public method of a provider. The method takes the event, and optionally an
`EventContext`:

```java
public class BillingConsumer {

    @Consumer
    public void on(OrderPlaced event, EventContext context) {
        // charge the customer
    }
}
```

`marlin g consumer billing -p orders --event OrderPlaced` writes one, registers it in the nearest
module, and writes a test.

- **The topic comes from the parameter's type.** A parameter without `@Event` fails the build, and
  says to add it.
- **The group** is `marlin.kafka.group-id`, or `app.name` when that isn't set. Every instance of
  the app shares the topic's partitions. Another consumer of the same topic needs its own group,
  such as `@Consumer(group = "billing-audit")`, or the build fails: each consumer would get only
  some of the events.
- **`concurrency`** (default 1) runs that many consumers on this instance, each on its own virtual
  thread. More than the topic has partitions leaves some idle.
- **Offsets are committed after the method returns,** so an event can arrive twice, for example
  after a crash. Handling it twice must be safe. `context.id()` (topic, partition and offset) is
  unique per event, if you need to remember what you've done.

### When a consumer fails

- **Retries.** A method that throws is tried again after a backoff: `marlin.kafka.retry-backoff`
  (1 s), doubling up to `retry-backoff-max` (30 s). That happens up to `attempts` times (default
  3), and `context.attempt()` says which try it is. While it waits, the partition is paused, so the
  consumer stays in its group, and the events behind it wait their turn.
- **Dead letters.** After the last attempt, the event goes to `<topic>.dlt` and the consumer moves
  on. Its headers say why:
  - `marlin-error`;
  - `marlin-original-topic`, `marlin-original-partition` and `marlin-original-offset`;
  - `marlin-attempts`;
  - `marlin-consumer`.
- **Bad payloads.** An event that can't be read, or that breaks its validation annotations, goes to
  the dead-letter topic at once, without retries.

## Topics

Under the `dev` and `test` profiles, the app creates missing topics, and their `.dlt` topics, with
the broker's defaults. Elsewhere it checks at startup that its consumers' topics exist. It fails
and names the missing ones, because partition counts and retention are decisions for production.
`marlin.kafka.create-topics: true` turns creation on anywhere.

## Settings

| Key | Default | What it does |
| --- | --- | --- |
| `marlin.kafka.bootstrap-servers` | required | The brokers, `host:port` separated by commas |
| `marlin.kafka.client-id` | `app.name` | The client id Kafka shows |
| `marlin.kafka.group-id` | `app.name` | The consumer group of consumers without their own |
| `marlin.kafka.send-timeout` | `30s` | How long `publish` waits for Kafka |
| `marlin.kafka.retry-backoff` / `retry-backoff-max` | `1s` / `30s` | The wait before a failed event is tried again |
| `marlin.kafka.create-topics` | true in `dev` and `test` | Create missing topics |
| `marlin.kafka.properties.*` | | Kafka client settings, passed as they are, such as `security.protocol: SASL_SSL` |

Values can come from [secrets](configuration.md#secrets), such as a SASL password in
`marlin.kafka.properties.sasl.jaas.config`.

## Testing

Tests start Kafka in Docker (`apache/kafka-native`), once for the whole run, and point
`marlin.kafka.bootstrap-servers` at it. `marlin.test.kafka.enabled: false` turns that off, and
`marlin.test.kafka.image` picks another image.

For tests without a broker, put `TestEvents` in place of Kafka. It keeps what's published, and
`deliver()` runs the app's consumers on the test's thread:

```java
TestEvents events = new TestEvents();
try (TestApp app = TestApp.builder(AppModule.class)
         .property("marlin.test.kafka.enabled", "false")
         .override(Events.class, events)
         .start()) {
    app.client().post("/orders", Map.of("customerId", "c-1", "total", 25));
    OrderPlaced placed = events.assertPublished(OrderPlaced.class, e -> e.customerId().equals("c-1"));
    events.deliver();
}
```

Like the outbox, `TestEvents` keeps an event published inside a transaction once the transaction
commits, and drops it if the transaction rolls back.

## Seeing it

- `marlin explain <module>` lists the topics the module's consumers read.
- `marlin-metadata.json` lists each topic with its event type, key and consumers.
- `/health` has an `outbox` check that reports the waiting events, the age of the oldest, and
  the parked ones. It stays up while Kafka is away: holding events until Kafka is back is the
  outbox's job, so a backlog doesn't take the app out of service.
- Metrics:
  - `kafka.published` and `kafka.publish.failed` count what's published;
  - `kafka.consumed` counts handled events by topic and result (`handled`, `retried` or
    `dead-lettered`);
  - `kafka.outbox.waiting`, `kafka.outbox.oldest` (seconds) and `kafka.outbox.parked` show the
    outbox. Alert on `oldest` growing.

An AsyncAPI document, a Dev UI section, `marlin topics` and event checks in `marlin contract
check` come in phase K3.
