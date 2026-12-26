---
title: Server-sent events
---

# Server-sent events

A route can keep its response open and send events as they happen: an order's status, a job's
progress, a new message. This uses server-sent events (SSE), which is plain HTTP. It passes
through proxies and load balancers, and browsers reconnect on their own. It's built into core and
works on both engines, so there's nothing to install.

## A stream route

Give a `@Get` route method an `EventStream` parameter and return `void`:

```java
@Controller("/orders")
public class OrderEvents {

    @Get("/{id}/progress")
    public void progress(@Param UUID id, EventStream stream) {
        stream.send("status", Map.of("id", id, "status", "packing"));
        stream.subscribe("order:" + id);
    }
}
```

- The other arguments are bound and checked before the stream opens. A bad `@Param` or `@Query`
  is still a 400, and access rules still apply.
- `send(data)` sends a String as text and anything else as JSON. `send(name, data)` names the
  event, and `send(ServerEvent)` sets everything:

  ```java
  stream.send(ServerEvent.of(order).name("order.paid").id(order.version().toString()));
  ```

- The method can return straight away. The stream stays open until the client leaves, you call
  `stream.close()`, or the app stops. `stream.onClose(task)` runs when it ends.

The build refuses a stream route that isn't GET (browsers' `EventSource` only sends GET), returns
a value, has `@Status`, reads a body, or takes two streams. Each error names the fix.

## Publishing from anywhere

Streams join channels with `subscribe`. Anything can publish to a channel through
`EventChannels`, which every provider can inject:

```java
@Injectable
public class Orders {
    private final EventChannels channels;

    public Orders(EventChannels channels) {
        this.channels = channels;
    }

    public void markPaid(Order order) {
        // ... save it, then tell whoever is watching
        channels.publish("order:" + order.id(), "order.paid", order);
    }
}
```

Channel names are yours. Put a tenant or user in the name, such as `orders:acme`, to keep each
audience's events apart. Who may open a stream is checked like any other route.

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

## In tests

`TestClient.events(path)` opens a stream, and `next()` waits up to 5 seconds for each event:

```java
try (TestEvents events = client.events("/orders/" + id + "/progress")) {
    assertEquals("packing", events.next("status").data(Status.class).status());
    client.post("/orders/" + id + "/pay", null);
    assertEquals("order.paid", events.next().name());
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
app.route(HttpMethod.GET, "/ticks", List.of(), ctx -> ctx.events(stream -> stream.send("tick", 1)), "ticks");
```
