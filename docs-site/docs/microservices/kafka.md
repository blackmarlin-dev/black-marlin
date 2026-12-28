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

Use events when other services need to hear that something happened, without the publisher
waiting for them or knowing who they are: an order placed, a payment settled, a user signed up.
For a question that needs an answer now, call the service over
[HTTP](../techniques/http-client.md) or [gRPC](grpc.md); for work this app does later on its own,
use a [queue](../techniques/queues.md).

## Quick start

```bash
marlin add kafka
marlin g event order-placed -p orders --topic orders.placed
marlin g consumer billing -p orders --event OrderPlaced
marlin topics
```

```text
TOPIC          EVENT        KEY      CONSUMERS
orders.placed  OrderPlaced  orderId  BillingConsumer.on
```

`marlin dev` needs a broker: `marlin add docker`, then `docker compose up -d kafka`. Tests start
their own ([Testing](#testing)).

`marlin add kafka` adds the dependency and `marlin.kafka.bootstrap-servers`, which reads
`KAFKA_BOOTSTRAP_SERVERS` and defaults to `localhost:9092`. It also writes `kafka/KafkaModule`,
which provides `Events`. When the app uses Postgres, the module gets an
[outbox](#inside-a-transaction-the-outbox) and the `marlin_outbox` migration, so events can be
published inside transactions. When it uses MongoDB and not Postgres, the outbox is in MongoDB
instead.

## Events

An event is a record with `@Event("topic")`:

```java
@Event("orders.placed")
public record OrderPlaced(
    @Key UUID orderId,
    @NotBlank String customerId,
    BigDecimal total) {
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

The event also carries the request's [trace](../techniques/tracing.md) in `traceparent` and
`tracestate` headers, through the outbox too. The consumer continues it, so its log lines share
the publisher's `trace_id`.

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

#### On MongoDB

An app on MongoDB without Postgres gets a `MongoOutbox`, which keeps the events in the
`marlin_outbox` collection:

```java
@Provides
static MongoOutbox outbox(Mongo mongo) {
    return new MongoOutbox(mongo);
}

@Provides
static Events events(Config config, MongoOutbox outbox) {
    return Kafka.builder().fromConfig(config).outbox(outbox).build();
}
```

It works as above, with these differences:

- Publishing in a `@Transactional` method writes the event in that MongoDB transaction, so it
  needs the replica set that MongoDB transactions need.
- The collection and its indexes are created at startup with the app's other collections; there's
  no migration to write.
- Instead of a lock, the relaying instance holds a lease in `marlin_outbox_lease`, renewed with
  each batch. It gives it up on shutdown, so another instance takes over at once. If it dies,
  another takes over when the lease lapses after 60 seconds (`new MongoOutbox(mongo, lease)`
  changes this; keep it longer than `marlin.kafka.send-timeout`).
- The relay numbers each event when it first reads it, so `Outbox.Entry.id()` is a `long` as on
  Postgres.

An app with both Postgres and MongoDB gets the Postgres outbox. Events published inside a MongoDB
transaction then fail and say so, since that outbox can't write in it. Give Kafka a `MongoOutbox`
instead if MongoDB is where those transactions run.

Without an outbox, publishing inside a transaction fails and says how to add one. The event would
go out even if the transaction rolled back.

#### When Kafka doesn't take an event

- **Kafka is down or slow.** Events stay in the outbox, and the relay tries again after
  `marlin.kafka.retry-backoff`, doubling up to `retry-backoff-max`. The order holds, and the app
  keeps serving requests.
- **Kafka will never take it** (it's larger than the broker allows, the topic name is invalid, or
  the app isn't authorized). The event is parked with the error, logged at error level, and the
  relay goes on with the rest. Inject `DatabaseOutbox` (or `MongoOutbox`) to deal with parked
  events:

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
- **Failures a retry can't fix.** Put `@NotRetryable` on your own exception, and an event whose
  consumer throws it goes to the dead-letter topic on the first attempt. Subclasses count too:

  ```java
  @NotRetryable
  public class CustomerGone extends RuntimeException { ... }
  ```

  Queue jobs follow the same rule; see [Your own exceptions](../overview/errors.md#your-own-exceptions).

### Interceptors

The interceptors that run around routes and gRPC calls can run around consumer methods too. Put
`@UseInterceptors` on a `@Consumer` method, or on the class to cover each of its consumers. The
interceptor is a provider of the module.

```java
@UseInterceptors(TimingInterceptor.class)
public class Billing {

    @Consumer
    @UseInterceptors(SkipTestOrders.class)
    public void on(OrderPlaced event) { ... }
}
```

```java
@Injectable
public class SkipTestOrders implements Interceptor {

    @Override
    public Object intercept(Invocation invocation) throws Exception {
        if (invocation.payload().orElse(null) instanceof OrderPlaced order
                && order.customerId().startsWith("test-")) {
            return null; // skipped: the method doesn't run; the event counts as handled
        }
        return invocation.proceed();
    }
}
```

- `invocation.type()` is `EVENT`. `invocation.payload()` is the event, and
  `invocation.details(EventContext.class)` gives the topic, partition, offset, key, headers and
  attempt.
- An event has no request, so `invocation.context()` and `invocation.route()` throw. Each error
  names the consumer and says what to read instead.
- The order is the app's event interceptors, then the class's, then the method's. They run inside
  the event's tenant.
- `proceed()` returns null, and what an interceptor returns is ignored. An exception out of the
  chain is retried and dead-lettered like one from the method.
- To run an interceptor around every consumer, name the kind:
  `app.useInterceptor(new TimingInterceptor(), Invocation.Type.EVENT)`. `app.useInterceptor(i)`
  alone is for routes only.
- `@UseGuards` on a consumer fails the build. An event has no caller to allow or deny, and the
  publisher was checked when it published. For a rule about the event's content, use an
  interceptor that skips the event, as above.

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

Values can come from [secrets](../overview/configuration.md#secrets), such as a SASL password in
`marlin.kafka.properties.sasl.jaas.config`.

### Rotating credentials

A [config reload](../overview/configuration.md#rotating-credentials) can change
`marlin.kafka.properties.*`, such as a new SASL password, without a restart:

1. The reload connects to Kafka with the new settings first. If Kafka refuses them, the reload is
   rejected, nothing changes, and the rejection says what Kafka answered. So give the Kafka user
   the new credentials before you change them in the app (for SCRAM, `kafka-configs --alter
   --add-config`).
2. Then publishing moves to a new producer. The old one finishes what it was sending.
3. Each consumer closes and reconnects with the new settings. It goes on from its last committed
   offset, so an event that was halfway through its retries starts them again.

A change to `marlin.kafka.bootstrap-servers` needs a restart, since it may name another cluster.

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
    OrderPlaced placed =
        events.assertPublished(OrderPlaced.class, e -> e.customerId().equals("c-1"));
    events.deliver();
}
```

Like the outbox, `TestEvents` keeps an event published inside a transaction once the transaction
commits, and drops it if the transaction rolls back.

## Seeing it

- **The Dev UI** (`/_marlin`, in `dev`) has an Events section:
  - each topic with its event type, its records, and each consumer's group, concurrency,
    attempts, interceptors and lag (how many events wait for that group);
  - the outbox: events waiting, the age of the oldest, and the parked ones, each with **Retry**
    and **Remove**;
  - a topic's dead letters, newest first, with the error, the consumer, the attempts and the
    payload.

  It refreshes every two seconds while the outbox has events waiting or a consumer lags.
- **AsyncAPI.** With [OpenAPI](../apis/openapi.md#configuration) on (it is in `dev`), the app
  also serves an AsyncAPI 3 document at `/asyncapi.json` (`marlin.asyncapi.path` moves it). It has a channel for each topic
  and its `.dlt` topic, the payload schemas, the `marlin-tenant`, `marlin-type` and dead-letter
  headers, the Kafka key, and an operation for each publish and each consumer, with its group.
- **`marlin topics`** lists the topics with their event, key and consumers. Run it in a folder of
  services or at a workspace's root instead, and it lists every topic with the services that
  declare and consume it:

  ```text
  $ marlin topics
  TOPIC          EVENT        KEY      CONSUMERS
  orders.placed  OrderPlaced  orderId  BillingConsumer.on
  ```

  In a [workspace](../fundamentals/workspaces.md), an event record in a library is listed under
  the library, such as `libs/events (OrderPlaced)`, even before an app consumes it. In an app
  that uses the library, its events show with their key and no consumers, since the app can
  publish them.
- **`marlin contract check`** also compares events between services. For each topic a service
  consumes, it checks the publisher's records against the consumer's. These are errors:
  - a field the consumer needs that the publisher doesn't send;
  - a different type on each side;
  - an enum constant the consumer's enum doesn't have;
  - a record of a sealed event the consumer doesn't permit.

  Each of these sends events to the dead-letter topic. Warnings cover fields that will always be
  null. It compares with the services `marlin.yml` links to and with the other Marlin services
  in the same folder that declare events.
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

## Deploying

`marlin add docker` and `marlin add kubernetes` include Kafka when the app uses marlin-kafka:

- **compose.yaml** runs one broker (`apache/kafka-native`) that is its own controller. The app
  reaches it at `kafka:29092`, and your machine at `localhost:9092` (`KAFKA_PORT` in `.env`
  moves it). `docker compose up -d kafka` gives `marlin dev` a broker. The broker keeps nothing on
  disk, so topics and events go with the container.
- **k8s/overlays/dev** runs the same broker as `kafka:9092`, and puts that address in the
  overlay's secrets.
- In both, the app starts with `--marlin.kafka.create-topics=true`, because the `prod` profile
  they run expects topics to exist.
- **k8s/overlays/prod** runs no broker. Put your cluster's address in `KAFKA_BOOTSTRAP_SERVERS`
  in its `secrets.env`, and its SASL or TLS settings under `marlin.kafka.properties`. Create the
  topics and their `.dlt` topics with the partitions and retention you need before the first
  deploy.

## Coming from Spring Boot or NestJS

| Spring for Apache Kafka | NestJS microservices (Kafka transport) | Black Marlin |
| --- | --- | --- |
| `KafkaTemplate.send(topic, key, value)` | `ClientKafka.emit(topic, payload)` | `events.publish(new OrderPlaced(...))`: the topic and key come from the record |
| `@KafkaListener(topics = "...")` | `@EventPattern("...")` | `@Consumer` on a method taking the event record |
| Serializers configured per topic | JSON by default | JSON, with the record's validation on both sides |
| `DefaultErrorHandler` with a `DeadLetterPublishingRecoverer` | Written by hand | Retries with backoff, then `<topic>.dlt`, by default |
| Transactional outbox from a library (or Debezium) | Written by hand | `DatabaseOutbox` or `MongoOutbox`, written by `marlin add kafka` |
| Spring Cloud Stream bindings | — | Not needed: one module, one record per topic |
| `@EmbeddedKafka` | A broker in Docker | Kafka in Docker for the whole test run, or `TestEvents` |

## When it fails

The build stops these, each with the fix:

```text
OrderShipped.java:7: error: Topic orders.placed has two event types,
com.example.shop.orders.event.OrderPlaced and
com.example.shop.orders.event.OrderShipped. A topic carries one type; for
several, make them records of one sealed interface with
@Event("orders.placed").
```

```text
BillingConsumer.java:19: error: BillingConsumer.onRefund takes String, which
has no @Event, so there's no topic to read. A consumer takes a record with
@Event("topic"): write one with `marlin g event <name>`, and take it instead
of String.
```

```text
AuditConsumer.java:9: error: BillingConsumer.on and AuditConsumer.on both
consume orders.placed in the app's group, so each would get only some of the
events. Give one its own group: @Consumer(group = "audit").
```

```text
BillingConsumer.java:16: error: @UseGuards on BillingConsumer.on can't work:
an event has no caller to allow or deny, and the publisher was checked when it
published. Remove it; if the rule is about the event's content, use an
interceptor that returns without calling proceed() to skip the event.
```

When it runs:

- **`publish` inside a transaction fails without an outbox**, and says how to add one.
  `marlin add kafka` writes one when the app has Postgres or MongoDB; for an app that got them
  later, delete `kafka/KafkaModule.java` and run `marlin add kafka` again.
- **Startup fails outside `dev` and `test` when a consumer's topic is missing**, naming the
  topics. Create them, with their `.dlt` topics, or set `marlin.kafka.create-topics: true`.
- **An event keeps landing on `<topic>.dlt`.** Its `marlin-error` header says why; the Dev UI's
  Events section shows the dead letters with their payloads.

## Related pages

- [Queues](../techniques/queues.md): background work inside one app
- [gRPC](grpc.md): calls between services that need an answer
- [Service discovery](service-discovery.md): finding the services an app calls
- [Workspaces](../fundamentals/workspaces.md): sharing event records in a library
- [Outbox with Kafka](../recipes/outbox-with-kafka.md): a recipe from start to finish
