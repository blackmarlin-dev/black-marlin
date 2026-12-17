# 0016. Redis as the shared store first; Kafka after the data layer, with an outbox

**Status:** accepted; marlin-redis built · **Date:** 2026-12-17 · Moves Redis, caching, Kafka and the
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

## As built (marlin-redis)
- Jedis 8 (`RedisClient`; `JedisPooled` is gone in 8) behind `Redis`, which applies
  `marlin.redis.prefix` to every key and channel and turns connection failures into errors
  naming `REDIS_URL`, without the password. `Redis` is also a `Lifecycle` (PING at startup), a
  `HealthCheck` and the app's `Broadcast`.
- Core gained `spi.Broadcast` (publish, subscribe, `Listener.onGap()`) and
  `Broadcast.Subscriber`. MarlinApp uses the one provided `Broadcast`, or one within the process,
  and connects every `Subscriber` at startup; `DatabaseAccessSource` is one. It also uses a
  provided `IdempotencyStore` unless one was set with `idempotencyStore(...)`. Two of either
  stop startup.
- Pub/sub uses one pattern subscription (`<prefix>*`) on a virtual thread that reconnects with
  backoff (100 ms to 5 s) and calls `onGap()` on every listener after a reconnect, because
  messages sent meanwhile are lost.
- `RedisIdempotencyStore`: the claim is one Lua script (GET, else SET with PX); keys are SHA-256
  of the store key. `RedisSessionStore`: JSON per session with PX, a set of ids per subject,
  writes in Lua; `touch` uses `SET XX`, so it can't revive a deleted session. Sessions stay in
  Postgres by default (already shared); switching is one line in `AccountsModule`.
- Rate-limit counters wait for S6; `Redis.increment(key, ttl)` is the fixed-window primitive.
- `RedisTestResource` in marlin-testcontainers starts `redis:8-alpine` for tests of apps with
  `marlin.redis.url` set. `marlin add redis` writes `redis/RedisModule` and the settings.

## Consequences
- Apps that don't add Redis or Kafka load none of their code ("pay for what you use").
- Store interfaces in core and marlin-security must be shaped so a networked store can back
  them (no in-process-only assumptions such as returning live mutable objects).
- RabbitMQ, a scheduler and multi-tenancy stay in the vision's "later" list.
