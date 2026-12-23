---
title: Locks
---

# Locks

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

## Your own store

`LockStore` has three methods: `tryAcquire`, `renew` and `release`. Implement them, then pass your
store to `Locks.of(store)` in `LocksModule`.
