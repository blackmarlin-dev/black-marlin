---
title: Events (EventEmitter)
---

# Events (EventEmitter)

marlin-events lets one module react to what happens in another, inside the same app. The
bookmarks module emits `BookmarkSaved`, and the digests module counts it, without either
importing the other. It does what `@nestjs/event-emitter` does for NestJS, or
`ApplicationEventPublisher` for Spring.

- Events are records, so a listener's type is checked by the compiler, not matched by a string.
- Listeners are found at build time and called directly from the generated wiring.
- A listener can wait for the transaction to commit, so nothing happens for a rolled-back save.

Events stay in this app and aren't stored. To reach other services, or for work that must
happen even if the app stops, use [Kafka](../microservices/kafka.md) or a
[queue job](queues.md).

## Quick start

```bash
marlin add events
```

```text
Updated build.gradle.kts
```

Emit an event from the module where it happens. Inject `AppEvents` like any provider:

```java
package com.example.shelf.bookmarks;

import dev.blackmarlin.events.AppEvents;
import java.util.UUID;

public class Bookmarks {

    private final AppEvents appEvents;

    public Bookmarks(AppEvents appEvents) {
        this.appEvents = appEvents;
    }

    public String save(String ownerEmail, String url) {
        String id = UUID.randomUUID().toString();
        // ... insert the row
        appEvents.emit(new BookmarkSaved(id, ownerEmail, url));
        return id;
    }
}
```

```java
public record BookmarkSaved(String id, String ownerEmail, String url) {
}
```

Listen in another module, with `@OnEvent` on a public method of a provider:

```java
package com.example.shelf.digests;

import com.example.shelf.bookmarks.BookmarkSaved;
import dev.blackmarlin.events.OnEvent;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class Digests {

    private final Map<String, Integer> saved = new ConcurrentHashMap<>();

    @OnEvent
    public void count(BookmarkSaved event) {
        saved.merge(event.ownerEmail(), 1, Integer::sum);
    }

    public int savedBy(String email) {
        return saved.getOrDefault(email, 0);
    }
}
```

`Digests` is listed in its module's `providers`, as any provider is. `BookmarksModule` doesn't
import `DigestsModule`, and a third module can listen to `BookmarkSaved` without changing either.

## When listeners run

`@OnEvent` takes three settings:

| Setting | Meaning | Default |
| --- | --- | --- |
| `when` | `NOW`: during `emit`. `AFTER_COMMIT`: once the transaction commits | `NOW` |
| `async` | Run on a virtual thread, so `emit` doesn't wait for it | `false` |
| `order` | Listeners for one event run lowest first | `0` |

### Now

A `NOW` listener runs before `emit` returns, on the same thread and in the same transaction. It
behaves like a direct call. What it throws comes out of `emit` as thrown, so a
`HttpStatusException` still answers with its status, and the transaction rolls back. A checked
exception comes out wrapped in a `ListenerException` that names the listener.

### After the commit

Mail, push notifications and calls to other services shouldn't happen for a save that rolls
back:

```java
@OnEvent(when = OnEvent.When.AFTER_COMMIT)
public void welcome(AccountCreated event) {
    mailer.send(event.email(), "Welcome to Shelf");
}
```

The listener runs once the transaction that emitted the event commits, and never if it rolls
back. Outside a transaction it runs at once. A failure is logged, and the commit stands.

### Async

`async = true` runs the listener on a virtual thread, after `emit` returns or after the commit.
The emitter never waits for it and never sees its failures, which are logged with the event and
the listener. Use it for slow work the request shouldn't wait for, such as recounting stats.

## Families of events

A listener can take an interface, and then runs for every event that implements it. A sealed
interface keeps the family closed:

```java
public sealed interface BookmarkEvent
        permits BookmarkSaved, BookmarkDeleted {
}

public record BookmarkSaved(String id, String ownerEmail, String url)
        implements BookmarkEvent {
}
```

```java
@OnEvent
public void tally(BookmarkEvent event) {
    counts.merge(event.getClass().getSimpleName(), 1, Integer::sum);
}
```

## Work that must happen

An event is lost if the app stops after the commit and before an `AFTER_COMMIT` or async
listener has run. For work that must happen, the listener adds a queue job during `emit`, in the
same transaction as the save:

```java
@OnEvent
public void scheduleReminder(BookmarkSaved event) {
    reminders.add(new Reminder(event.id()));   // a Queue<Reminder>
}
```

The job is saved with the bookmark or not at all, and the queue retries it until it's done.

## Seeing events

`marlin explain` lists what a module's providers listen to, in the order they run:

```text
$ marlin explain OrdersModule
...
  Listens to:
    OrderPlaced -> Stock.reserve (order -1)
    OrderPlaced -> Receipts.send (after the commit)
    OrderPlaced -> Stock.report (async)
```

In the dev profile, the Dev UI's **App events** section at `/_marlin` shows each event type with
its listeners and how often it was emitted, the last 50 emits, and what async and after-commit
listeners threw. Those run after the emitter has moved on, so their exceptions are logged
rather than thrown, and the section is the quickest place to see them. Outside the Dev UI
nothing is kept.

## Testing

`AppEvents.record()` keeps what was emitted while it's open:

```java
package com.example.shelf.bookmarks;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import com.example.shelf.digests.Digests;
import dev.blackmarlin.events.AppEvents;
import dev.blackmarlin.testing.MarlinTest;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class BookmarksTest {

    @Test
    void savingABookmarkTellsTheDigest(Bookmarks bookmarks,
            Digests digests, AppEvents appEvents) {
        try (AppEvents.Recording recorded = appEvents.record()) {
            bookmarks.save("joy@mail.test", "https://openjdk.org");

            assertEquals(1, recorded.of(BookmarkSaved.class).size());
            assertEquals(1, digests.savedBy("joy@mail.test"));
        }
    }
}
```

`recorded.of(BookmarkEvent.class)` returns every event of a family.

## Coming from Spring Boot or NestJS

| NestJS or Spring Boot | Black Marlin |
| --- | --- |
| `eventEmitter.emit("bookmark.saved", payload)` | `appEvents.emit(new BookmarkSaved(...))` |
| `@OnEvent("bookmark.saved")` | `@OnEvent` on a method taking `BookmarkSaved` |
| `@OnEvent("bookmark.*")` | A listener taking a sealed interface |
| `@OnEvent(..., { async: true })` | `@OnEvent(async = true)` |
| Spring `@EventListener` | `@OnEvent` |
| Spring `@TransactionalEventListener` | `@OnEvent(when = OnEvent.When.AFTER_COMMIT)` |

NestJS's listeners run in the middle of the request, so a receipt can go out for an order that
was never saved. In Marlin that's one setting away.

## When it fails

A listener takes the event and nothing else. The build stops otherwise:

```
Digests.count is an @OnEvent listener, so it takes one parameter, the event:
  count(BookmarkSaved event). Inject anything else it needs into the
  constructor of Digests.
```

The build also stops for a listener that isn't public, is static, returns a value, takes
`Object` or a generic type, or is on a controller. A provider with `@OnEvent` methods that no
module lists is a warning, since its listeners would never run.

A listener that emits an event whose listeners emit it again stops at 16 levels, and the
message names the listeners that go round:

```
Ping was emitted 16 events deep: a listener emits an event whose listeners
  emit it again: Ping → Listeners#pong, then Ping again. Break the cycle, such
  as by emitting a different event, or by checking whether the work is done
  already.
```

## Related pages

- [Background jobs and queues](queues.md): work that must happen, retried until it does.
- [Kafka](../microservices/kafka.md): events between services, kept until they're read.
- [Server-sent events](server-sent-events.md): pushing what happened to browsers.
- [Transactions](../overview/interceptors.md#transactions): when a commit happens.
