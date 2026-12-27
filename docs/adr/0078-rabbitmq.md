# 0078. RabbitMQ in marlin-rabbitmq

**Status:** proposed, after launch · **Date:** 2026-12-27 · **Builds on:** [0020](0020-queue-with-postgres-redis-and-memory-stores.md), [0036](0036-kafka-events-and-outbox.md)

## Context
Marlin has two ways to move work and events: marlin-queue (jobs on Postgres, Redis or memory)
and marlin-kafka (events with an outbox). Many teams already run RabbitMQ, and NestJS, Spring
and Laravel all support it, so "can I use our Rabbit?" is one of the first questions from teams
moving over. RabbitMQ is also a better fit than Kafka for work queues with per-message
acknowledgement, routing keys and delayed redelivery.

## Decision

### Same shape as Kafka
A developer who knows `@Event`, `Events.publish` and `@Consumer` already knows this module:
```java
@Event(value = "orders.placed", exchange = "orders")
public record OrderPlaced(UUID orderId, String customerId, BigDecimal total) {}

events.publish(new OrderPlaced(order.id(), order.customerId(), order.total()));

@Consumer(queue = "billing.orders")
public void on(OrderPlaced event, EventContext context) { ... }
```
- `marlin-rabbitmq` uses only `com.rabbitmq:amqp-client`, blocking on virtual threads, and
  installs through the `Feature` SPI. `@Event`, `Events`, `@Consumer` and `EventContext` move to a
  small shared module so both brokers use the same annotations; an app has Kafka or RabbitMQ,
  and the processor rejects both on one event, naming the fix.
- **Routing.** The `@Event` value is the routing key; `exchange` defaults to
  `marlin.rabbitmq.exchange` (a topic exchange named after the app). `@Consumer(queue = ...,
  bindings = "orders.*")` declares a durable queue bound to the exchange.
- **Publishing.** Publisher confirms are on: `publish` returns when the broker has the message.
  Inside a transaction it goes through the same `marlin_outbox` table and relay as Kafka.
- **Consuming.** Manual acknowledgement after the method returns; prefetch from `concurrency`.
  A thrown exception is retried with backoff through a delay queue, up to `attempts`, then the
  message goes to the queue's dead-letter exchange (`<queue>.dlq`). Unreadable payloads go there
  at once.
- **Headers.** The tenant (`marlin-tenant`), the event type for sealed unions (`marlin-type`) and
  the trace context (ADR 0076), as with Kafka.

### Around it
- Declarations (exchanges, queues, bindings, dead-letter queues) are made at startup in dev and
  test, and checked in prod (`marlin.rabbitmq.declare: check|create`), failing startup with the
  missing name and the fix.
- Health reports the connection and each consumer; metrics record published, consumed, retried
  and dead-lettered counts. The Dev UI lists queues with their depth and the dead-lettered
  messages, with Retry and Remove.
- `marlin add rabbitmq` adds the module, the compose service, config with `${RABBITMQ_URL}`, the
  Testcontainers setup for tests, and the deployment env (ADR 0017). Tests can also use an
  in-memory broker that runs consumers inline, like the queue's memory store.
- Quorum queues by default; classic queues and streams are settings.

## Not doing
- RabbitMQ as a marlin-queue store: jobs keep their own semantics and tables.
- AMQP 1.0 or other brokers (ActiveMQ, NATS, SQS) in this ADR; the shared event module makes
  each a later module of the same shape.

## Consequences
- Moving between Kafka and RabbitMQ is mostly a module swap; handler code stays.
- Extracting the shared event annotations is a source-compatible move for Kafka apps, done in
  the same release with re-exports.
