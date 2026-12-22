# 0036. Kafka: typed events, consumers checked at build time, and an outbox

**Status:** accepted; K1 and K2 built · **Date:** 2026-12-19 · **Builds on:** [0016](0016-redis-stores-then-kafka-with-outbox.md), [0020](0020-queue-with-postgres-redis-and-memory-stores.md)

## Context
ADR 0016 put Kafka after the data layer, with an outbox, and sketched `@Consumer` methods, a
`Producer<T>`, a dead-letter topic, topics in the metadata and an AsyncAPI document. The data
layer, the queue and service contracts are now built, so the open questions can be settled.

What developers need, and where the usual options fall short:

- **Publishing when data changes.** Sending after the commit loses the event if the process dies
  in between; sending before it publishes changes that rolled back. Spring's `KafkaTemplate` and
  NestJS's `ClientKafka` leave the outbox to the developer.
- **Knowing who publishes what.** In Spring and NestJS a topic is a string in two codebases, and a
  renamed field breaks consumers at runtime.
- **Bad messages.** A message that can't be read, or that breaks validation, must not block its
  partition or be retried forever.
- **Tenancy and tracing.** ADR 0014 made multi-tenancy part of the data layer. A consumer must run
  for the tenant that published the event, or tenant filters would read the wrong rows.

## Decision

### A new module, `marlin-kafka`
It uses only `org.apache.kafka:kafka-clients`, with blocking calls on virtual threads
(ADR 0013). It installs through the `Feature` SPI. An app that doesn't add it loads none of it.

### Events are records that name their topic
```java
@Event("orders.placed")
public record OrderPlaced(@Key UUID orderId, String customerId, BigDecimal total) {}
```
- `@Event` on a record (or a sealed interface; see below) is the one place a topic gets its
  payload type. The processor generates `OrderPlaced_Event` with the topic, the key extractor and
  the JSON codec, so there's no reflection.
- `@Key` on one component sets the Kafka key, and so the partition and the order. Without
  `@Key`, events have no key and Kafka spreads them across partitions.
- A sealed interface with `@Event` puts several record types on one topic (`OrderEvent` permits
  `OrderPlaced` and `OrderCancelled`). Each message carries the record's name in a `marlin-type`
  header, and the metadata lists them as a union, as it does for HTTP (ADR 0033).
- Payloads are JSON written by core's `Json`, the same as HTTP bodies, so `@Mask` and the
  validation annotations apply. Avro, Protobuf and a schema registry are left for later.
- This replaces ADR 0016's `Producer<T>`: the topic comes from the type, so the two can't
  disagree.

### Publishing with `Events`
```java
events.publish(new OrderPlaced(order.id(), order.customerId(), order.total()));
```
- `Events` is provided by `KafkaModule`, the way `Queues` and `Db` are.
- **Outside a transaction**, `publish` sends now and returns when Kafka has acknowledged it.
  The producer is idempotent with `acks=all`.
- **Inside a transaction**, `publish` writes the event to the outbox in that transaction, and it's
  sent after the commit. A rollback discards it.
- An app with a database whose `KafkaModule` has no outbox can't publish inside a transaction: the
  call fails and names the fix (`marlin add kafka` writes the outbox when the app uses Postgres,
  or MongoDB without Postgres: see ADR 0047).
  Events are never silently sent after the commit without durability.
- The current tenant (from `DataScope`) goes into a `marlin-tenant` header, and the trace context
  into `traceparent`.

### The outbox has its own table
- `marlin_outbox` holds one row per event: topic, key, headers, payload and the time it was added.
  The rows are written with the transaction.
- ADR 0020 suggested reusing the queue's table. It isn't reused, because queue jobs are claimed
  out of order by many workers on many instances. An outbox must keep the order of each key's
  events, or a consumer could see `OrderCancelled` before `OrderPlaced`.
- **The relay:** one instance at a time holds a Postgres advisory lock and sends rows in id order,
  in batches, deleting each batch once Kafka has acknowledged it. Another instance takes over
  within seconds if the holder dies. Delivery is at least once.
- A commit on the same instance wakes the relay. Other instances poll every 500 ms.
- **Failures:**
  - Errors Kafka may recover from (broker down, timeouts) are retried with backoff, holding the
    order.
  - Errors it won't recover from (message too large, no authorization) park the row with the error
    and the relay goes on. Parked rows show in the Dev UI with Retry and Remove, and are logged at
    error level.
- The health check reports the backlog and the age of the oldest row. Metrics record both.

### Consuming with `@Consumer`
```java
@Consumer
public void on(OrderPlaced event, EventContext context) { ... }
```
- `@Consumer` goes on a public method of a provider. It takes the event and, optionally, an
  `EventContext` (key, headers, partition, offset, time).
- The topic comes from the parameter's type. The group comes from `group =`, defaulting to
  `marlin.kafka.group-id`, which is the app's name. `concurrency` sets how many consumers this
  instance runs in the group.
- Each consumer is a virtual thread with its own `KafkaConsumer`, handling records in partition
  order. Offsets are committed after the method returns, so delivery is at least once and
  handlers must be safe to repeat. `EventContext.id()` (topic, partition and offset) helps with
  deduplication.
- The handler runs inside `Tenants.runAs` for the `marlin-tenant` header, and continues the
  trace.
- **Failures:**
  - A thrown exception retries the record in place, with backoff, up to `attempts` (default 3).
    While it backs off, the partition is paused, so the consumer keeps polling and isn't removed
    from the group.
  - After the last attempt, the record goes to `<topic>.dlt` with the error, the original topic,
    partition and offset, and the attempt count in headers. The consumer then moves on.
  - A payload that can't be read, or that breaks its validation annotations, goes to the
    dead-letter topic at once, without retries.
- **Build-time checks**, each with a failing-build test: the method shape; a parameter type
  without `@Event`; a `@Consumer` on a controller; two consumers for the same type in the same
  group; an invalid topic name (Kafka allows letters, digits, `.`, `_`, `-`, up to 249 characters);
  more than one `@Key` component; a `@Key` component that's nullable or not a simple value.

### Topics, startup and configuration
- `marlin.kafka.bootstrap-servers`, `client-id` and `group-id` configure the module.
  `marlin.kafka.properties.*` passes any client setting through (SASL, TLS), and values can be
  `Secret`s (ADR 0024). The settings rotate like other connections (ADR 0024 C4).
- At startup the app checks that every topic it publishes to or consumes exists. Under the `dev`
  and `test` profiles it creates missing topics with one partition. Elsewhere startup fails, names
  the missing topics and says to create them, because partition counts and retention are
  decisions for production.

### Seeing it
- Topics, their event types, publishers and consumers go into `marlin-metadata.json`, with
  `cli/src/metadata.rs` updated in the same change.
- An AsyncAPI 3 document is served at `/asyncapi.json`, built from the metadata the way OpenAPI
  is.
- `marlin topics` lists topics with their publishers and consumers.
- `marlin contract check` (ADR 0032) also compares the events a service consumes with the
  services that publish them.
- The Dev UI gains an Events section: topics, consumer lag, the outbox backlog and parked rows,
  and recent dead letters.
- `marlin add docker` and `kubernetes` include Kafka when the app uses it (ADR 0017).

### Tests
- `KafkaTestResource` starts Kafka in Docker (the `apache/kafka-native` image), the way
  `PostgresTestResource` starts Postgres.
- `TestEvents` captures published events in unit tests without a broker, with
  `assertPublished(OrderPlaced.class, e -> ...)`.

### `marlin add kafka`
Writes `KafkaModule`, the settings and, when the app uses Postgres, the `marlin_outbox` migration
and the outbox in the module. `marlin g event <Name> --topic t` writes an `@Event` record, and
`marlin g consumer <Name>` writes a consumer and its test.

## Phases
- **K1:** `@Event`, `@Key`, `@Consumer`, `Events` (sending directly), consumers with retries and
  dead letters, tenant and trace headers, topic checks at startup, `KafkaTestResource`,
  `TestEvents`, topics in the metadata, `marlin add kafka`, `marlin g event|consumer`.
- **K2:** the outbox: `marlin_outbox`, publishing inside transactions, the relay, parked rows, and
  the health check and metrics.
- **K3:** AsyncAPI, the Dev UI Events section, `marlin topics`, event contracts in
  `marlin contract check`, and Kafka in the deployment files.

## As built (K1)
- `marlin-kafka` uses kafka-clients 4.4.0. Tests use `apache/kafka-native:4.4.0` through
  Testcontainers' Kafka module, in `KafkaTestResource` in marlin-testcontainers.
- **`TestEvents` is in marlin-kafka, not marlin-testing,** so marlin-testing doesn't depend on
  Kafka. A test puts it in place of Kafka with `override(Events.class, events)`. `deliver()` runs
  the app's consumers on the test's thread, and `assertPublished` checks what was published.
- **Tenants.** Core's `DataScope` gained `runIn(scope, work)`, and marlin-data's `Tenants`
  implements it with `runAs`. Consumers restore the tenant through it, so marlin-kafka depends only
  on core.
- **No `traceparent` yet.** The framework doesn't carry a trace context anywhere; its OTLP export
  is metrics only. Events will carry one when tracing exists.
- **Topics.** At startup the app checks the topics its consumers read, and their `.dlt` topics.
  Under `create-topics` (on in `dev` and `test`), a topic is also created before its first publish.
  Elsewhere, publishing to a missing topic fails after `send-timeout` with a message that says to
  check the brokers and the topic.
- **`@Key`** takes a String, UUID, Long, Integer, Short, BigInteger, a primitive number or an enum.
  Nullability isn't checked; a null key is sent as no key.
- **Generated `<Type>_Event`** classes have a `TYPE` constant for wiring and a public constructor
  for `ServiceLoader`. They're listed in `META-INF/services/dev.blackmarlin.kafka.EventType` even
  in builds without modules, so a library of shared events works. An event type from the class
  path whose library wasn't built with the processor gets its `_Event` class in the app that
  consumes it.
- **Two consumers of one topic in one group** fail the build, and again at startup, which covers
  consumers in other jars.
- **The metadata** gains `events`: topic, type, records, keys and consumers, with each event's
  schema in `schemas`. `marlin explain <module>` lists what the module's consumers read. The
  OpenAPI builder is unchanged, since events aren't HTTP routes.
- **`marlin g event <name> [--topic t]`** writes the record into the layout's event folder:
  `event/` (layer), `domain/` (hexagonal), `api/` (modular), or the module folder (feature).
  **`marlin g consumer <name> --event <Event>`** writes the consumer into `consumer/` (layer),
  `adapter/messaging/` (hexagonal) or `internal/` (modular). It registers the consumer and writes
  a `TestEvents` test, filling the event's components with sample values.

## As built (K2)
- **`Outbox`** is an interface in marlin-kafka; **`DatabaseOutbox(db)`** keeps events in
  `marlin_outbox` (id, topic, key, headers as JSON text, payload, added_at, attempts, error,
  parked_at). marlin-kafka depends on marlin-data at compile time only, so apps without a database
  don't need it. `Kafka.builder().outbox(outbox)` turns it on.
- **`marlin add kafka`** on a Postgres app writes the migration and a `KafkaModule` that provides
  `DatabaseOutbox` beside `Events` and exports both. Providing it, rather than building it inside
  the `Events` method, is what makes its health check and metrics run. Apps without Postgres get
  Kafka alone and a note that says how to add the outbox.
- **Publishing.** Inside a transaction on the outbox's Db, `publish` validates the event, inserts
  the row and wakes the relay after the commit. Inside a transaction on another `Transactions`, it
  fails as before, naming the fix. The tenant and `marlin-type` headers are stored with the row.
- **The relay** is one virtual thread per instance. Each batch (up to 500 rows) runs in its own
  transaction that first calls `pg_try_advisory_xact_lock` with `DatabaseOutbox.RELAY_LOCK`, so
  the lock ends with the transaction and a dead holder frees it as soon as Postgres drops its
  connection. The relay sends the batch asynchronously, waits for every acknowledgement, deletes
  what Kafka took, parks what it never will, and keeps the rest with the error and attempt count.
  After a failure Kafka may recover from, it waits `retry-backoff`, doubling to
  `retry-backoff-max`, and tries the same rows again. A full batch is followed at once by the
  next; otherwise the relay waits for a commit or 500 ms.
- **Parked** are `RecordTooLargeException`, `RecordBatchTooLargeException`,
  `InvalidTopicException`, `InvalidRecordException`, `AuthorizationException` and
  `SerializationException`. Each is logged at error level with the row id and the fix.
  `DatabaseOutbox.parked(limit)`, `retry(id)` and `remove(id)` are the API the Dev UI will use in
  K3.
- **Order.** Rows are relayed in id order. Events from one transaction keep their order. Events
  from transactions that commit concurrently go out in id order, which may differ from commit
  order: that only matters for one key written by two concurrent transactions, whose order was
  a race anyway.
- **Health and metrics.** The `outbox` check reports `waiting`, `oldestSeconds` and `parked`, and
  stays up: a backlog while Kafka is away is the outbox doing its job, and failing readiness would
  take every instance out of service at once. Gauges `kafka.outbox.waiting`, `kafka.outbox.oldest`
  (seconds) and `kafka.outbox.parked` read one cached query a second.
- **`TestEvents`** also follows transactions: an event published inside one is recorded after the
  commit and dropped on rollback.

## As built (K3)
- **Metadata.** A consumer whose provider is listed in two modules is recorded once.
  `EventContext` no longer gets a schema of its own.
- **AsyncAPI 3.** marlin-openapi's `AsyncApiBuilder` reads the `events` section of
  `marlin-metadata.json`, with the same schema code as OpenAPI. Whenever OpenAPI is on and the app
  has events, the app serves the result at `marlin.asyncapi.path` (`/asyncapi.json`). It contains:
  - a channel per topic, with its address, and a `<topic>.dlt` channel for consumed topics;
  - one message per event type, with the `marlin-tenant` header, `marlin-type` as an enum of a
    sealed event's records, the dead-letter headers on the `.dlt` message, and a Kafka key
    binding;
  - a `send` operation per topic, and a `receive` operation per consumer, with its group and
    concurrency;
  - servers from `marlin.kafka.bootstrap-servers`.
- **Dev UI.** marlin-kafka registers these when `marlin.dev.enabled` is on:
  - `/_marlin/api/events` lists the topics with each consumer's lag (one Admin call per refresh,
    3 s timeout) and the outbox's figures.
  - `parked`, `retry` and `remove` act on the outbox; the actions need the `X-Marlin-Dev`
    header.
  - `dead-letters?topic=` reads the newest records of `<topic>.dlt` without joining a group.

  `TestEvents` apps show their types and consumers in a `test` mode. marlin-dev's page has an
  Events section between Queues and Health.
- **CLI.**
  - `marlin topics` lists a project's topics from its metadata. In a services folder it lists
    every topic with the services that declare and consume it.
  - `marlin contract check` compares the records of each topic a project consumes with every
    linked or sibling Marlin project that declares the topic. It reuses the HTTP checks' type
    comparison, adding sealed records the consumer doesn't permit.
  - MCP has `marlin_topics`.
- **Deployment files.**
  - `compose.yaml` runs `apache/kafka-native:4.4.0` as a single KRaft node. It has an internal
    listener for the app (`kafka:29092`) and one for the host (`localhost:${KAFKA_PORT:-9092}`),
    and no volume.
  - The Kubernetes dev overlay has a `kafka.yaml` with `enableServiceLinks: false`, because the
    image turns every `KAFKA_*` variable into a broker setting.
  - Both start the app with `--marlin.kafka.create-topics=true`, since they run the `prod`
    profile against an empty broker.
- **Rotation (ADR 0024 C4).** `Kafka.builder().fromConfig(config)` watches
  `marlin.kafka.properties.*`:
  - `check` calls `describeCluster` through an Admin client built with the new properties, with
    a timeout of at most 10 s. A refusal or timeout rejects the reload.
  - `apply` swaps the properties and the producer. The old producer closes in the background, and
    a send that races the swap moves to the new one. Then each consumer loop wakes, closes its
    consumer and opens a new one, going on from its committed offset.
  - `bootstrap-servers` stays restart-required.
- **Deferred.** The `traceparent` header waits until the framework has tracing.

## Consequences
- A topic's payload type lives in one record, and the build checks every consumer against it.
  Services that share events share or copy the record. `marlin contract check` catches copies
  that drift apart.
- Publishing inside a transaction is safe by default on Postgres. An outbox row costs one insert
  in the transaction.
- One relay at a time limits outbox throughput to what one instance can send, in batches. That
  covers most apps. Partitioned relays can come later without changing the API.
- Handlers must be safe to repeat, as with the queue.
- Not now: Kafka transactions (exactly-once read-process-write), Avro or Protobuf with a schema
  registry, Kafka Streams, and other brokers (RabbitMQ, NATS) behind the same API.
