---
title: Server-sent events (SSE)
---

# Server-sent events

A route can keep its response open and send events as they happen: a new bookmark, an order's
status, a job's progress. This uses server-sent events (SSE), which is plain HTTP. It passes
through proxies and load balancers, and browsers reconnect on their own. Events go one way,
from the server to the client, which is what most screens that update live need.

## Quick start

Nothing to install: SSE is built into core and works on both engines. Give a `@Get` route
method an `EventStream` parameter and return `void`. In the shelf app from
[First steps](../introduction/first-steps/index.md), each signed-in account gets a stream of its
own bookmark events, so a second tab shows a bookmark saved in the first:

```java
package com.example.shelf.bookmarks.controller;

import com.example.shelf.bookmarks.service.BookmarkEvents;
import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.EventStream;

/** A stream of the caller's own bookmark events, open until they leave. */
@Authenticated
@Controller("/bookmarks/events")
public class BookmarkEventsController {

    @Get
    public void watch(@CurrentUser Principal caller, EventStream stream) {
        stream.subscribe(BookmarkEvents.channel(caller.subject()));
    }
}
```

```bash
curl -N http://localhost:6275/bookmarks/events -H "Authorization: Bearer $TOKEN"
```

```text
: open

event: bookmark.saved
data: {"id":"01a2b57c-...","ownerId":"23f94a5d-...","url":"https://openjdk.org/...",...}

```

The response is `text/event-stream`, with `Cache-Control: no-cache` and
`X-Accel-Buffering: no`. The request log shows the stream when it opens:

```text
GET  /bookmarks/events  200  3.3 ms
```

## A stream route

- The other arguments are bound and checked before the stream opens. A bad `@Param` or `@Query`
  is still a 400, and access rules still apply: without a sign-in, `/bookmarks/events` answers
  401 like any other route.
- `send(data)` sends a String as text and anything else as JSON. `send(name, data)` names the
  event, and `send(ServerEvent)` sets everything:

  ```java
  stream.send(ServerEvent.of(order).name("order.paid").id(order.version().toString()));
  ```

- The method can return straight away, as `watch` does. The stream stays open until the client
  leaves, you call `stream.close()`, or the app stops. `stream.onClose(task)` runs when it ends.

## Publishing from anywhere

Streams join channels with `subscribe`. Anything can publish to a channel through
`EventChannels`, which every provider can inject:

```java
package com.example.shelf.bookmarks.service;

import com.example.shelf.bookmarks.entity.Bookmark;
import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.core.http.EventChannels;

/** Tells an account's open tabs what changed, through GET /bookmarks/events. */
@Injectable
public class BookmarkEvents {

    private final EventChannels channels;

    public BookmarkEvents(EventChannels channels) {
        this.channels = channels;
    }

    /** One channel per account, so a stream only sees its owner's bookmarks. */
    public static String channel(String ownerId) {
        return "bookmarks:" + ownerId;
    }

    public void saved(Bookmark bookmark) {
        channels.publish(channel(bookmark.ownerId()), "bookmark.saved", bookmark);
    }
}
```

The controller that saves a bookmark publishes it:

```java
    @Post
    @Status(201)
    public Bookmark create(@CurrentUser Principal caller,
                           @Body CreateBookmarkRequest request) {
        Bookmark saved = service.create(caller.subject(), request);
        events.saved(saved);
        return saved;
    }
```

Channel names are yours. Put a tenant or user in the name, as `bookmarks:<owner>` does, to keep
each audience's events apart. Who may open a stream is checked like any other route.

When the app runs several instances with Redis (`marlin add redis`), events published on one
instance reach streams on all of them. Without Redis they reach streams on the same instance.
Delivery is best effort. If Redis reports a gap, the streams that could have missed events are
closed, so their clients reconnect and reload what they show.

## Reconnecting and resuming

Give events ids, and a reconnecting client sends the last one back. `stream.lastEventId()` has
it, so the route can send what was missed:

```java
@Get("/feed")
public void feed(EventStream stream) {
    long after = stream.lastEventId().map(Long::parseLong).orElse(0L);
    for (Message m : messages.after(after)) {
        stream.send(ServerEvent.of(m).name("message").id(String.valueOf(m.id())));
    }
    stream.subscribe("feed");
}
```

Marlin doesn't keep old events itself: replay what your own tables or outbox hold.
`ServerEvent.retry(Duration)` tells clients how long to wait before reconnecting.

## Clients that leave, slow clients and shutdown

| Setting | Default | What it does |
| --- | --- | --- |
| `marlin.server.events.heartbeat` | `15s` | A `: keep-alive` comment after this long without events. It stops proxies from closing an idle stream, and a failed write tells the app the client has gone. |
| `marlin.server.events.buffer` | `256` | Events queued for one stream. A client that falls this far behind is disconnected with a warning, instead of holding memory; it reconnects and resumes. |

- Event streams are never compressed. They carry `X-Accel-Buffering: no`, so nginx passes each
  event on at once.
- When the app stops, open streams close straight away, so clients reconnect to another
  instance instead of holding up the shutdown. New streams get 503 with `Retry-After: 1`.
- The `http.server.event_streams` metric counts the streams open now. Each one holds a
  connection, so mind `marlin.server.max-connections` when many clients watch at once.

## From the TypeScript client

`marlin ts-client` gives each stream route a call that takes handlers and returns a subscription:

```ts
const live = api.orderEvents.progress({ id }, {
  onEvent(event) {
    if (event.name === "status") setStatus(event.data);
  },
  onError(error, retrying) {
    if (!retrying) showProblem(error);
  },
});

// Later, such as when the component unmounts:
live.close();
```

- The client streams with `fetch`, so the client's headers and credentials go with it, including
  bearer tokens and their refresh. `EventSource` can't send those.
- `event.data` is parsed JSON when the server sent JSON, otherwise the text. `event.text` is
  always the raw text.
- It reconnects when the connection drops, after the server's retry hint or `Retry-After`, and
  sends `Last-Event-ID`. It stops for good on a refusal such as 400, 401 or 404.
- `api.orderEvents.progress.url({ id })` gives the address, for a plain `EventSource` on
  cookie-based sessions.
- It needs a `fetch` that can stream response bodies, as browsers, Node and Bun have.

The client's query cache uses a stream of its own to refresh screens when anyone changes their
data: see [Changes made elsewhere](../apis/typescript-client.md#changes-made-elsewhere).

## Testing

`TestClient.events(path)` opens a stream, and `next()` waits up to 5 seconds for each event:

```java
package com.example.shelf.bookmarks.controller;

import static com.example.shelf.bookmarks.controller.BookmarksControllerTest.signedIn;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import com.example.shelf.bookmarks.entity.Bookmark;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestEvents;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class BookmarkEventsTest {

    @Test
    void anotherTabSeesTheNewBookmark(TestClient client) {
        var lea = signedIn(client, "lea@mail.test");

        try (TestEvents tab = lea.events("/bookmarks/events")) {
            var loom = Map.of("url", "https://openjdk.org/loom", "title", "Loom");
            lea.post("/bookmarks", loom);

            Bookmark seen = tab.next("bookmark.saved").data(Bookmark.class);
            assertEquals("Loom", seen.title());
        }
    }

    @Test
    void aStreamNeedsASignIn(TestClient client) {
        try (TestEvents anonymous = client.events("/bookmarks/events")) {
            assertEquals(401, anonymous.status());
        }
    }
}
```

Send `Last-Event-ID` with `client.withHeader("Last-Event-ID", "41").events(...)` to test resuming.
A route that refuses (a 400 or 401) gives `status()` and `body()` instead of events.
`close()` leaves like a closed tab. The app notices at its next heartbeat, so set
`marlin.server.events.heartbeat` low in tests that wait for `onClose`.

## Without the processor

`ctx.events(stream -> ...)` opens a stream from any handler, which is what the generated code
calls:

```java
app.route(HttpMethod.GET, "/ticks", List.of(),
    ctx -> ctx.events(stream -> stream.send("tick", 1)), "ticks");
```

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `SseEmitter`, or `Flux<ServerSentEvent>` in WebFlux | `@Sse()` returning an `Observable` | An `EventStream` parameter on a `@Get` route |
| `emitter.send(event().name("x").data(d))` | `subject.next({ type: "x", data: d })` | `stream.send("x", d)` |
| Your own registry of emitters | A `Subject` per audience | `stream.subscribe(channel)` and `EventChannels.publish(...)` |
| Redis pub/sub, wired by hand | Redis pub/sub, wired by hand | Built in when the app has Redis |
| `emitter.onCompletion(...)` | `finalize()` on the Observable | `stream.onClose(...)` |
| `WebTestClient` and `StepVerifier` | `supertest` with a stream parser | `client.events(path)` and `next(name)` |

## When it fails

The build checks stream routes and names the fix.

**A route that isn't GET**:

```text
error: POST /bookmarks/events opens an event stream, but browsers' EventSource only sends
  GET. Make it a @Get route; send what the stream needs as @Param or @Query.
```

**A return value**:

```text
error: BookmarkEventsController.watch opens an event stream, so its answer is the events
  it sends. Make it return void and send values with stream.send(...).
```

**`@Status`**:

```text
error: @Status on BookmarkEventsController.watch has no effect: an event stream always
  answers 200. Remove @Status.
```

**A `@Body`**:

```text
error: BookmarkEventsController.watch opens an event stream, so it can't read a request
  body. Send what the stream needs as @Param or @Query.
```

**Two `EventStream` parameters**:

```text
error: BookmarkEventsController.watch takes two EventStream parameters. A route opens one
  stream; remove the second.
```

**A stream that stops arriving** in a browser, while curl works, is usually a proxy buffering
the response. Marlin sends `X-Accel-Buffering: no` for nginx; other proxies need response
buffering turned off for `text/event-stream`.

## Related pages

- [Queues](queues.md): publish an event when a background job finishes
- [TypeScript client](../apis/typescript-client.md): stream calls, and the query cache's live
  refresh
- [Metrics and operations](ops.md): `http.server.event_streams`
- [Access rules](../security/access-rules.md): who may open a stream
