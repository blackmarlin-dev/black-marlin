# 0054. Locks and leader election for app code

**Status:** accepted; built · **Date:** 2026-12-22 · **Builds on:** [0016](0016-redis-stores-then-kafka-with-outbox.md), [0036](0036-kafka-events-and-outbox.md), [0047](0047-mongodb-in-marlin-mongo.md)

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

### Phase 1 as built (2026-12-23)
- `Locks.of(store)` with `tryRun`, `tryAcquire` and `acquire(name, lease, wait)`. `acquire`
  retries with a wait that doubles from 25 ms to 500 ms, then throws `LockUnavailable` (409).
  Names are 1 to 200 characters; leases are at least 100 ms.
- Each acquisition is a new owner (the host name and two random parts), so a second `acquire`
  of a held name waits even on the same instance. One daemon thread renews every held lock at a
  third of its lease. A store that answers "not yours" marks the lock lost at once; a store that
  fails marks it lost only once a whole lease has passed without a renewal. `Locks` is a
  `Lifecycle`: on stop it releases what it holds.
- `LockStore` is three calls: `tryAcquire(name, owner, lease)` returns the new token or -1,
  `renew(name, owner, token, lease)` and `release(name, owner, token)`.
- Postgres: one `insert ... on conflict (name) do update ... where owner is null or lease_until
  < now() returning token`, so leases use the database's clock. The `marlin_locks` table keeps
  the row after release, so the token keeps growing.
- MongoDB: `findOneAndUpdate` with an upsert and an update pipeline that takes the lock only when
  it's free or lapsed (`$$NOW`); an upsert can't filter on `$expr`, so the check is in the
  pipeline. A duplicate key from a racing upsert means someone else won.
- Redis: Lua scripts. The token is a counter in its own key (`locks:<name>:token`), so it
  survives the lock key expiring.
- `marlin add locks` picks Postgres (with the migration), then MongoDB (writing `MongoModule`
  if missing), then Redis, then memory with a note. `marlin remove locks` keeps the migration.
- One contract test suite runs on each store, including eight threads racing for one lock.

### Phase 2 as built (2026-12-23)
- `@Leader(value, lease = "30s")`. The build checks the name (1 to 200 characters, unique), the
  lease (a number and `ms`, `s`, `m` or `h`, at least 100 ms), and that the method is public, not
  static, takes nothing and returns `void`. The wiring registers it with `Leaders`, as `@Worker`
  is registered with `Workers`.
- `LocksFeature` starts a `LeaderRunner` when the app has leaders, and refuses to start with
  leaders but no `Locks` (naming `marlin add locks`) or with two `Locks`. Each leader has a
  virtual thread trying its lock every third of the lease (100 ms to 5 s). The holder runs the
  method on another virtual thread and checks `lock.isHeld()` while it runs. A lost lock or the
  app stopping interrupts the method; one that ignores the interrupt is waited for, with a
  warning, before this instance tries to lead again. A method that throws releases the lock and
  waits 1 s, doubling to 30 s, before trying again. Leaders are off in the `test` profile unless
  `marlin.leaders.enabled` is true, as scheduled jobs are.
- The scheduler keeps its `JobLock` for claiming each run. A lock is a lease on who runs now, not
  a record that a run at a given time happened, so a second instance could repeat a run that
  finished quickly; the stores stay separate. Instead, when the app has `Locks`, each scheduled run
  also holds `marlin.job:<job name>` (30 s, renewed) until it ends, and a run due while another
  instance holds it is skipped. There's no `overlap` switch: a job never overlapped itself on one
  instance either. marlin-scheduler now depends on marlin-locks.
- `LockStore.holder(name)`, a default method, says who holds a lock: the owner, token and lease
  left, on the store's clock. The four stores implement it. `GET /_marlin/api/locks` and the Dev
  UI's **Locks** section show each leader's state here, its holder and its last error, and the
  locks this instance holds.
- The Kafka outbox relay and the change stream leases are unchanged, as planned.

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
