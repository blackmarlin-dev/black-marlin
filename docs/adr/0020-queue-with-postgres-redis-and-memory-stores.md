# 0020. Queue: @Worker methods, typed queues, Postgres, Redis or memory

**Status:** accepted; built · **Date:** 2026-12-18

## Context
Apps need work done outside the request, with retries: email, invoices, calls to slow services.
NestJS developers use BullMQ, which keeps jobs in Redis and offers delays, priorities, retries
with backoff, a failed list and concurrency per worker. Spring and Quarkus have no equivalent
built in.

Many Black Marlin apps run on Postgres alone. A job written in the same transaction as the data
it's about is the outbox pattern, which the Kafka step will need as well.

The scheduler ([0019](0019-scheduler-from-annotations-with-optional-locks.md)) already runs jobs
on time; a queue runs them on demand.

## Decision
- **A new module, `marlin-queue`.** Its `Feature` hands the generated workers to the app's
  `Queues`.
- **`@Worker("name")` on public methods of providers.**
  - The method takes the payload, and optionally a `QueueJob`.
  - The processor checks the method shape, the payload type (a class without type arguments),
    the queue name, the concurrency, one worker per queue, and that it isn't on a controller.
  - It registers each worker in the module wiring:
    `Workers.of(c).worker(name, Type.class, handler, source, concurrency)`.
- **Typed queues from a provided `Queues`.**
  - `queues.of(name, Type.class)` returns a `Queue<T>`.
  - `queue.job(payload)` takes options: `id` (dedupe while the job exists), `delay`/`at`,
    `priority` (-100..100, higher first), `attempts` and `backoff`.
  - A queue carries one payload type, checked against its worker at startup.
  - `Queues` is provided by a module with its store, the same way `Db` and `Redis` are, so the
    choice of store is visible code.
- **A `QueueStore` SPI with three stores.** Each one passes the same contract tests: priority and
  order, dedupe, delays, ownership, retry, reclaim, trim, and concurrent claims each won once.
  - `InMemoryQueueStore` is the default. It warns under `prod`.
  - `DatabaseQueueStore` uses `marlin_queue_jobs` and claims with
    `UPDATE … WHERE id = (SELECT … FOR UPDATE SKIP LOCKED)`. Adds join the caller's transaction.
  - `RedisQueueStore` makes one Lua script per operation, with sorted sets for each state and a
    hash per job. Keys are hash-tagged per queue for Redis Cluster.
- **After commit.** Core's `Transactions` gains `afterCommit(Runnable)`, and Db implements it.
  Stores that can't join a transaction get the job after the commit, and never on rollback.
- **Runs.**
  - Each slot is a virtual thread that claims, runs and records.
  - Leases (30 s) are extended by a heartbeat while a job runs. A job whose lease ran out goes back
    to waiting, or fails when out of attempts.
  - Delivery is at least once.
  - Backoff is exponential with jitter, capped at an hour, or fixed, or none.
  - A payload that can't be read fails at once.
  - Shutdown waits for the grace period, then interrupts and puts the jobs back.
  - Adds on the same instance wake an idle worker; others are found by polling (1 s).
- **Dev UI.**
  - A Queues section shows counts per state, the job lists with payload and error, and Retry and
    Remove.
  - Changes require the `X-Marlin-Dev` header.
- **`marlin add queue`** writes `QueueModule` with the Redis store, else the Postgres store and its
  migration, else memory.

## Consequences
- An app on Postgres gets a durable, transactional queue without new infrastructure. The Kafka
  step can reuse this table, and its "added with the transaction" rule, as its outbox.
- Workers must be safe to repeat, as with any at-least-once queue.
- Latency for jobs added on another instance is up to the poll interval. Redis pub/sub or
  Postgres `LISTEN/NOTIFY` wake-ups can come later without changing the API.
- Not yet: flows, per-queue rate limits, progress events, pausing. A workflow engine such as
  Temporal stays an optional integration for long multi-step processes.
