---
title: Distributed locks
---

# Distributed locks

marlin-locks makes sure only one instance of the app does something at a time: writing a
report, importing a file for an account, or reading an external feed. The locks are kept in the
database the app already runs, so there's nothing new to operate.

## Quick start

```bash
marlin add locks
```

```text
Updated build.gradle.kts
Created src/main/resources/db/migration/V8__marlin_locks.sql
Created src/main/java/com/example/shelf/locks/LocksModule.java
Updated src/main/java/com/example/shelf/AppModule.java
```

`locks/LocksModule` provides `Locks` with a store, chosen in this order:

- **Postgres**, if the app has it, along with the `marlin_locks` migration;
- **MongoDB**, if it has that, in the `marlin_locks` collection;
- **Redis**, if it has that (one Redis server, not Redlock);
- **memory**, otherwise. Memory locks only stop work on the same instance, so they suit tests
  and apps that run as one instance.


Run `marlin db sync` for the new table, and import `LocksModule` in the modules whose services
use locks.

## Running work on one instance

`tryRun` runs the work here if no other instance holds the lock, and skips it otherwise:

```java
package com.example.shelf.bookmarks.service;

import com.example.shelf.bookmarks.entity.Bookmark;
import com.example.shelf.bookmarks.repository.BookmarksRepository;
import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.locks.Locks;
import dev.blackmarlin.storage.Storage;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

@Injectable
public class BookmarksReport {

    private final Locks locks;
    private final BookmarksRepository bookmarks;
    private final Storage storage;

    public BookmarksReport(Locks locks, BookmarksRepository bookmarks, Storage storage) {
        this.locks = locks;
        this.bookmarks = bookmarks;
        this.storage = storage;
    }

    /** False when another instance is already writing it. */
    public boolean rebuildIfFree() {
        return locks.tryRun("bookmarks:report", Duration.ofMinutes(5), this::rebuild);
    }

    private void rebuild() {
        StringBuilder csv = new StringBuilder("owner,url\n");
        for (Bookmark row : bookmarks.findAll()) {
            csv.append(row.ownerId()).append(',').append(row.url()).append('\n');
        }
        byte[] body = csv.toString().getBytes(StandardCharsets.UTF_8);
        storage.put("reports/bookmarks.csv", body, "text/csv");
    }
}
```

The lock is released when the work returns or throws. `BookmarksModule` imports `LocksModule`
(and `StorageModule`, for `Storage`).

## Holding a lock

`acquire` waits for the lock, up to the wait you give, then holds it until you close it. This
import lets one import run per account at a time:

```java
package com.example.shelf.bookmarks.service;

import com.example.shelf.bookmarks.dto.CreateBookmarkRequest;
import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.locks.Lock;
import dev.blackmarlin.locks.Locks;
import java.time.Duration;
import java.util.List;

@Injectable
public class BookmarkImports {

    private final Locks locks;
    private final BookmarksService bookmarks;

    public BookmarkImports(Locks locks, BookmarksService bookmarks) {
        this.locks = locks;
        this.bookmarks = bookmarks;
    }

    /** One import per account at a time; a second waits up to 10s, then gets a 409. */
    public int importAll(String ownerId, List<CreateBookmarkRequest> rows) {
        String name = "bookmarks:import:" + ownerId;
        var lease = Duration.ofSeconds(30);
        try (Lock lock = locks.acquire(name, lease, Duration.ofSeconds(10))) {
            for (CreateBookmarkRequest row : rows) {
                if (!lock.isHeld()) {
                    throw new IllegalStateException("Lost " + name + "; stopping");
                }
                bookmarks.create(ownerId, row);
            }
            return rows.size();
        }
    }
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

`BookmarkImports` above checks it before each row. When the app stops, it releases the locks it
holds.

## A leader on one instance

Some work runs all the time but must run on one instance only, such as reading an external feed.
Put `@Leader` on a public provider method that takes nothing. Here `FeedClient` and `Stock` stand
for your own classes:

```java
package com.example.shelf.feeds;

import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.locks.Leader;

@Injectable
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

For work that runs on a schedule rather than all the time, use a
[scheduled job](scheduler.md). With locks in the app, a job's runs never overlap across instances.

## Fencing tokens

`isHeld()` can't catch everything. An instance can check it, pause, and then write after its lease
has lapsed. The fencing token handles that case. `lock.token()` is a number that grows every time
any instance takes that lock. Pass the token along with the write, and have the resource refuse
tokens older than the last one it saw:

```java
try (Lock lock = locks.acquire("order:" + id, Duration.ofSeconds(30),
        Duration.ofSeconds(10))) {
    int updated = db.update("""
        update orders set status = 'charged', lock_token = ?
        where id = ? and (lock_token is null or lock_token < ?)""",
        lock.token(), id, lock.token());
    if (updated == 0) {
        throw new IllegalStateException("A newer holder of order:" + id + " wrote it");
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

## Testing

With Postgres, MongoDB or Redis, tests use the same store in Docker as the rest of the app. A test
can hold a lock itself, through `Locks` as a test parameter, to act as another instance:

```java
package com.example.shelf.bookmarks.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.shelf.AppModule;
import com.example.shelf.bookmarks.service.BookmarksReport;
import dev.blackmarlin.locks.Lock;
import dev.blackmarlin.locks.LockUnavailable;
import dev.blackmarlin.locks.Locks;
import dev.blackmarlin.testing.MarlinTest;
import java.time.Duration;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class BookmarkLocksTest {

    @Test
    void skipsTheReportWhileAnotherHolderHasIt(Locks locks, BookmarksReport report) {
        var lease = Duration.ofSeconds(30);
        try (Lock held = locks.acquire("bookmarks:report", lease, Duration.ZERO)) {
            assertFalse(report.rebuildIfFree());
        }
        assertTrue(report.rebuildIfFree());
    }

    @Test
    void aSecondHolderWaitsThenGivesUp(Locks locks) {
        var lease = Duration.ofSeconds(30);
        String name = "bookmarks:import:ada";
        try (Lock first = locks.acquire(name, lease, Duration.ZERO)) {
            var e = assertThrows(LockUnavailable.class,
                () -> locks.acquire(name, lease, Duration.ofMillis(200)));
            assertEquals(409, e.status());
        }
    }
}
```

To use memory locks instead of the database, override `Locks`:

```java
TestApp.builder(AppModule.class)
    .override(Locks.class, Locks.of(new MemoryLocks()))
    .start();
```

Leaders don't run in the `test` profile, so they don't start in the middle of other tests. Call
the method in a test, or turn leaders on for one test class:
`@MarlinTest(value = AppModule.class, properties = "marlin.leaders.enabled=true")`.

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

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| ShedLock's `@SchedulerLock`, or Spring Integration's `LockRegistry` | Redlock, or a Redis `SET NX` by hand | `marlin add locks`, in the app's own database |
| `lockRegistry.obtain(key).tryLock(...)` | `redlock.acquire([key], ttl)` | `locks.acquire(name, lease, wait)` or `tryRun` |
| Spring Cloud's leader election, or Spring Integration's `LeaderInitiator` | A library such as `@nestjs-cloud/leader` | `@Leader("feature:name")` |
| A version column, by hand | A version column, by hand | `lock.token()`, a fencing token |

## When it fails

**A leader that takes a parameter**:

```text
WarehouseFeed.java:18: error: WarehouseFeed.read is a @Leader, so it takes nothing:
  read(). Inject what it needs into WarehouseFeed's constructor.
```

**Two leaders with one lock name**:

```text
WarehouseFeed.java:22: error: Two @Leader methods use lock inventory:warehouse-feed:
  WarehouseFeed.prices and WarehouseFeed.read. Give one another name, so each has its
  own lock.
```

**A lease the build can't read**:

```text
WarehouseFeed.java:18: error: @Leader on WarehouseFeed.read: lease "30 seconds" isn't a
  duration of at least 100ms. Use a number and ms, s, m or h, such as lease = "30s".
```

**A provider with a leader that no module lists**:

```text
warning: WarehouseFeed has @Leader methods but no @Module lists it in providers, so they
  never run. Add it to a module's providers.
```

**A lock that stays busy** past the wait answers 409:

```text
Lock bookmarks:import:ada is held elsewhere, and it wasn't free after 200 ms. Try again,
  or wait longer with locks.acquire(name, lease, wait).
```

**A lease that's too short**:

```text
IllegalArgumentException: Lock bookmarks:report needs a lease of at least 100 ms, longer
  than a pause the work might take, such as Duration.ofSeconds(30).
```

## Related pages

- [Scheduler](scheduler.md): jobs that run on a schedule, once across instances
- [Queues](queues.md): work that several instances share
- [SQL](../data/sql.md): `db.update`, for writes that check a fencing token
