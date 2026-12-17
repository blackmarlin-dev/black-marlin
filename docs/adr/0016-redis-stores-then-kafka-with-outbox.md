# 0016. Redis as the shared store first; Kafka after the data layer, with an outbox

**Status:** accepted, not built yet · **Date:** 2026-12-17 · Moves Redis, caching, Kafka and the
outbox out of the vision's "later, if users ask" list

## Context
The vision deferred messaging and caching until two production teams asked for them. Marlin's
own features now need a store that every instance of an app shares:

- `@Idempotent` keeps keys in memory, so behind a load balancer a retry that reaches another
  instance runs twice.
- Rate limiting (ADR 0015, S6) needs counters all instances see.
- Roles and permissions loaded from the database (S3) are cached per user; an invalidation on
  one instance has to reach the others.
- Accounts (S5) need fast storage for sessions and revoked refresh tokens.

Kafka is different. The common need is "publish an event when this row changes". Sending after
the commit loses the event if the process dies in between, and sending before it publishes
events for changes that rolled back. The fix is an outbox, written in the same transaction,
which needs the data layer (ADR 0014).

## Decision
- **`marlin-redis`, before S6.** `marlin add redis` adds the module, `marlin.redis.url`, a health
  check and Redis in Docker for tests (like Postgres in ADR 0012). Providing it backs the
  existing store interfaces (idempotency, rate limits, access-cache invalidation, sessions)
  with Redis; app code doesn't change. A small injectable `RedisClient` covers direct use.
  It uses a blocking client (such as Jedis): calls run on virtual threads, the blocking-handler
  model of ADR 0013, so there's no Netty or reactive API.
- **Caching as its own step.** `@Cached` on provider methods, generated like `@Transactional`
  (ADR 0009, no proxies), in memory by default and Redis when added.
- **Kafka after marlin-data.** `@Consumer(topic = ...)` methods on providers with typed payloads;
  the processor generates the consumer wiring and reuses build-time validation, sending bad
  messages to a dead-letter topic with the reason. An injectable `Producer<T>`, and
  `outbox.publish(...)` inside a transaction once marlin-data exists. A virtual thread per
  partition, retries with backoff. Topics and payload types go into `marlin-metadata.json`;
  a consumer whose payload doesn't match the topic's producers fails the build. `marlin topics`
  lists them, and an AsyncAPI document is generated like OpenAPI. Only `kafka-clients` is used.
- **Order:** S3, S4, S5, marlin-redis, S6, marlin-data, Kafka with the outbox. Protocol work
  (ADR 0013) fits around marlin-data.

## Consequences
- Apps that don't add Redis or Kafka load none of their code ("pay for what you use").
- Store interfaces in core and marlin-security must be shaped so a networked store can back
  them (no in-process-only assumptions such as returning live mutable objects).
- RabbitMQ, a scheduler and multi-tenancy stay in the vision's "later" list.
