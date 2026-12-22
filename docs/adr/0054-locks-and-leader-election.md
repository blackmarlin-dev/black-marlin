# 0054. Locks and leader election for app code

**Status:** proposed · **Date:** 2026-12-22 · **Builds on:** [0016](0016-redis-stores-then-kafka-with-outbox.md), [0036](0036-kafka-events-and-outbox.md), [0047](0047-mongodb-in-marlin-mongo.md)

## Context
Several parts of Marlin already make sure only one instance does something:
- the scheduler's `JobLock` (Redis or Postgres), so a scheduled job runs once per tick;
- the Kafka outbox relay: a Postgres advisory lock (`DatabaseOutbox`) or a lease in
  `marlin_outbox_lease` (`MongoOutbox`);
- MongoDB startup migrations (`marlin_migration_lock`) and Flyway's own lock;
- `@OnChange` listeners, each holding a lease in `marlin_change_streams`.

Apps need the same thing and have no API for it: "only one instance rebuilds the search index",
"don't charge this order twice at once", "one instance consumes this external feed". NestJS's
reliability docs recommend a distributed lock (Redlock or a database lock) and leave it to the
developer. The roadmap's Later list has "a `Locks` API over Postgres or Redis, with leases and
fencing tokens, and leader election on top".

A lock across processes is a lease: the holder can pause (garbage collection, a slow disk) past
its lease while another takes over. A fencing token, a number that grows with every new holder,
lets the protected resource refuse the old holder's late writes.

## Decision

### `Locks`, in a new module, marlin-locks
```java
// Run it here if no other instance is, or skip:
boolean ran = locks.tryRun("rebuild-search-index", Duration.ofMinutes(5), () -> search.rebuild());

// Wait up to 10 s for the lock, then hold it:
try (Lock lock = locks.acquire("order:" + id, Duration.ofSeconds(30), Duration.ofSeconds(10))) {
    payments.charge(order, lock.token());   // the fencing token: pass it to what you write
}
```

- A `Lock` is renewed in the background at a third of its lease while held, and released on
  `close()`. `lock.isHeld()` turns false once renewal fails; work that must not run unlocked
  checks it between steps.
- `token()` is a fencing token: it increases each time any instance takes the lock. The store
  keeps it per name.
- `acquire` throws `LockUnavailable` (a 409 through ADR 0051) when the wait runs out.

### Stores: the database the app already has
- **Postgres** (`DatabaseLocks`, a `marlin_locks` table with the name, owner, lease and token;
  the migration comes with `marlin add locks`), **Redis** (`RedisLocks`: `SET NX PX` plus a
  script to renew and release only if still the owner; one Redis, not Redlock), **MongoDB**
  (`MongoLocks`: a `marlin_locks` collection, the upsert-and-lease pattern the outbox and change
  streams already use), and **memory** for tests and single-instance apps.
- Each implements the same small SPI, and the module takes each store's dependency as
  `compileOnly`, as marlin-kafka does for its outboxes. `marlin add locks` picks the store the
  app has (Postgres, then MongoDB, then Redis), or memory with a note.

### Leader election on top
- `@Leader("feed-reader")` on a provider method that takes no arguments: the method runs on one
  instance at a time while it holds the lock, starting when the instance wins and interrupted
  when it loses the lease or the app stops. When it returns or throws, the lock is released and
  any instance may take over; a method meant to run for ever loops.
- The processor checks the method and writes it into the wiring, as it does for `@Worker` and
  `@OnChange`. The Dev UI shows each lock and leader, its holder and its lease.

### Marlin's own locks
- The scheduler's `JobLock` stores become `Locks` stores, so `marlin add scheduler` and
  `marlin add locks` share one table or collection. The outbox relay and change stream leases
  move to `Locks` when they're next changed; the Postgres advisory lock stays where a lock must
  end with a transaction.

## Phases
1. marlin-locks with `Locks`, `Lock`, fencing tokens, the Postgres, MongoDB, Redis and memory
   stores, `marlin add locks`, tests on each store.
2. `@Leader`, the Dev UI view, the scheduler on top.

## Not doing
- Redlock across several Redis servers: its safety depends on timing assumptions; one Redis or
  the database is simpler to reason about, with fencing tokens for correctness.
- ZooKeeper, etcd or Consul sessions. Consul could be a store later, since marlin-consul exists.
- Read/write or counting locks.

## Consequences
- Apps get one way to do once-only work, on the database they already run.
- The fencing token makes correctness possible but not automatic: the guide shows passing it to
  a conditional write.
- Marlin's internal locks converge on one implementation over time.
