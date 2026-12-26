---
title: Distributed locks
---

# Distributed locks

marlin-locks makes sure only one instance of the app does something at a time. Examples are
rebuilding a search index, charging an order, or reading an external feed. The locks are kept in
the database the app already runs.

```bash
marlin add locks
```

`marlin add locks` adds the dependency and writes `locks/LocksModule`. It provides `Locks` with a
store, chosen in this order:

- **Postgres**, if the app has it, along with the `marlin_locks` migration;
- **MongoDB**, if it has that, in the `marlin_locks` collection;
- **Redis**, if it has that (one Redis server, not Redlock);
- **memory**, otherwise. Memory locks only stop work on the same instance, so they suit tests
  and apps that run as one instance.

Import `LocksModule` in the modules whose services use locks.

## Running work on one instance

`tryRun` runs the work here if no other instance holds the lock, and skips it otherwise:

```java
public class SearchIndex {
    private final Locks locks;

    public SearchIndex(Locks locks) {
        this.locks = locks;
    }

    /** False when another instance is already rebuilding it. */
    public boolean rebuildIfFree() {
        return locks.tryRun("rebuild-search-index", Duration.ofMinutes(5), this::rebuild);
    }
}
```

The lock is released when the work returns or throws.

## Holding a lock

`acquire` waits for the lock, up to the wait you give, then holds it until you close it:

```java
try (Lock lock = locks.acquire("order:" + id, Duration.ofSeconds(30), Duration.ofSeconds(10))) {
    payments.charge(order, lock.token());
}
```

- If the lock isn't free before the wait runs out, `acquire` throws `LockUnavailable`. In a
  request, that answers 409 and asks the caller to try again.
- `tryAcquire(name, lease)` doesn't wait: it returns an empty `Optional` when another instance
  holds the lock.
- Every acquisition counts as a new owner. A second `acquire` of the same name, even on the same
  instance, waits like any other.

### Leases and renewal

A lock is a lease. It lapses after the lease you give unless it's renewed, so a crashed instance
doesn't hold it for ever. While you hold a `Lock`, Marlin renews it in the background at a third
of the lease.

Renewal can fail. The database may be unreachable, or the instance may pause past its lease (a
long garbage collection, for example) while another instance takes the lock over. After that,
`lock.isHeld()` returns false. Long work should check it between steps:

```java
try (Lock lock = locks.acquire("import:" + feed, Duration.ofMinutes(1), Duration.ZERO)) {
    for (Batch batch : feed.batches()) {
        if (!lock.isHeld()) {
            throw new IllegalStateException("Lost the import lock; another instance carries on");
        }
        importer.save(batch);
    }
}
```

When the app stops, it releases the locks it holds.

## A leader on one instance

Some work runs all the time but must run on one instance only, such as reading an external feed.
Put `@Leader` on a public provider method that takes nothing:

```java
public class WarehouseFeed {
    private final FeedClient feed;
    private final Stock stock;

    public WarehouseFeed(FeedClient feed, Stock stock) {
        this.feed = feed;
        this.stock = stock;
    }

    @Leader("inventory:warehouse-feed")
    public void read() throws InterruptedException {
        while (!Thread.currentThread().isInterrupted()) {
            feed.next().forEach(stock::apply);
        }
    }
}
```

- Every instance tries to take the lock named in `@Leader`. The one that gets it runs the method,
  on its own virtual thread, and keeps the lock renewed.
- If the lock is lost (its lease ran out, or the store says another instance has it), the method
  is interrupted. It's also interrupted when the app stops. Check
  `Thread.currentThread().isInterrupted()`, or let `InterruptedException` end the method.
- When the method returns or throws, the lock is released and any instance may take it, this one
  included. A method that throws is tried again after a pause that grows to 30 seconds. A method
  meant to run for ever loops, as above.
- `lease` sets how long the lock lasts without renewal (`30s` by default; `500ms`, `2m` and `1h`
  also work). After a crash, another instance takes over within about that long.

Names like `inventory:warehouse-feed`, with the feature first, keep leaders easy to find. Two
`@Leader` methods can't share a name, and the build says so. It also checks that the method is
public, takes nothing and returns `void`.

Leaders don't run in the `test` profile, so they don't start in the middle of other tests. Call
the method in a test, or turn leaders on for one test class:
`@MarlinTest(value = AppModule.class, properties = "marlin.leaders.enabled=true")`.

For work that runs on a schedule rather than all the time, use a
[scheduled job](scheduler.md). With locks in the app, a job's runs never overlap across instances.

## Fencing tokens

`isHeld()` can't catch everything. An instance can check it, pause, and then write after its lease
has lapsed. The fencing token handles that case. `lock.token()` is a number that grows every time
any instance takes that lock. Pass the token along with the write, and have the resource refuse
tokens older than the last one it saw:

```java
try (Lock lock = locks.acquire("order:" + id, Duration.ofSeconds(30), Duration.ofSeconds(10))) {
    int updated = db.update("""
        update orders set status = 'charged', lock_token = ?
        where id = ? and (lock_token is null or lock_token < ?)""",
        lock.token(), id, lock.token());
    if (updated == 0) {
        throw new IllegalStateException("A newer holder of order:" + id + " already wrote it");
    }
}
```

A late write from an old holder carries a smaller token, matches no row, and changes nothing.

## Names and leases

- Names are 1 to 200 characters. Put the thing being protected in the name, such as
  `"order:" + id`, so unrelated work doesn't wait.
- Leases are at least 100 ms. Pick one longer than a pause you'd expect, but short enough that
  another instance takes over soon after a crash.
- Postgres and MongoDB time leases with the database's clock, so instances don't need their
  clocks in sync. Redis times them in Redis.

## In tests

With Postgres, MongoDB or Redis, tests use the same store in Docker as the rest of the app. To
use memory locks instead, override `Locks`:

```java
TestApp.builder(AppModule.class).override(Locks.class, Locks.of(new MemoryLocks())).start();
```

## In the Dev UI

The Dev UI's **Locks** section shows each `@Leader` method, whether this instance leads it, and
which instance holds its lock, with its token and the lease left. It also lists the locks this
instance holds. `GET /_marlin/api/locks` returns the same data as JSON.

## Configuration

| Key | Default | What it does |
| --- | --- | --- |
| `marlin.leaders.enabled` | `false` in the test profile, else `true` | whether `@Leader` methods run here |
| `marlin.server.shutdown-grace` | `10s` | how long shutdown waits for an interrupted leader to finish |

## Your own store

`LockStore` has three methods to implement: `tryAcquire`, `renew` and `release`. A fourth,
`holder`, tells the Dev UI who holds a lock; it's optional. Pass your store to `Locks.of(store)` in
`LocksModule`.
