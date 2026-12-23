# 0064. Server-sent events

**Status:** accepted; built · **Date:** 2026-12-24 · **Builds on:** [0013](0013-two-engines-and-protocols-on-helidon.md), [0043](0043-client-query-cache.md)

## Context
Apps need to push to browsers and mobile clients: an order's status, a job's progress, a
notification badge, and (ADR 0043 phase 4) cache tags that tell open tabs to refetch. ADR 0013
put server-sent events (SSE) first among streaming protocols. SSE is plain HTTP, one way, and
passes through proxies and load balancers. Browsers reconnect on their own and resume with
`Last-Event-ID`. WebSockets are a separate, later decision.

Until now a route could stream bytes (`Download`), but nothing kept a response open and sent
events as they happened. Nothing noticed a client that had gone, and nothing carried an event
published on one instance to clients connected to another.

## Decision

### A route parameter
A route method takes an `EventStream` and returns `void`:

```java
@Get("/orders/{shop}/live")
public void live(@Param String shop, EventStream stream) {
    stream.subscribe("orders:" + shop);
    stream.send("hello", Map.of("shop", shop));
}
```

- The processor binds and checks the other arguments first, then calls the method inside
  `ctx.events(stream -> ...)`. A bad argument is still a 400, and access rules still run, before
  any stream opens.
- The build fails, naming the fix, when a stream route:
  - isn't GET, because `EventSource` only sends GET;
  - returns a value;
  - has `@Status`;
  - reads a body;
  - takes two streams.
- Without the processor, `ctx.events(handler)` is the same thing.

### The stream
- `send(data)`, `send(name, data)` and `send(ServerEvent)`. A `ServerEvent` has a name, id, data
  and retry hint. A String goes as text; anything else goes as JSON through the app's `Json`.
- `comment(text)`, `lastEventId()` (from the reconnecting client), `isOpen()`, `onClose(task)`
  and `close()`.
- The response is `text/event-stream`. It is never compressed, and it carries
  `X-Accel-Buffering: no` so nginx doesn't hold events back.
- The method can return at once. The stream stays open for its subscriptions until the client
  leaves, the app calls `close()`, or the app stops.
- A writer thread (virtual) sends events published from other threads and a `: keep-alive`
  comment after `marlin.server.events.heartbeat` (default 15 s) without events. A failed write
  closes the stream, so a client that left is noticed within one heartbeat, and the stream's
  `onClose` tasks then run.
- Each stream queues at most `marlin.server.events.buffer` events (default 256) for a slow
  client. When the queue is full, the stream is closed with a warning rather than letting memory
  grow; the client reconnects and resumes.

### Channels across instances
- `EventChannels`, injectable anywhere, publishes to every stream subscribed to a channel:
  `channels.publish("orders:" + shop, ServerEvent.of(order).name("order.paid"))`.
- Events travel on the app's `Broadcast`: in the process by default, or through Redis with
  marlin-redis, so a client connected to any instance gets them.
- Delivery is best effort. When the broadcast reports a gap, the streams that could have missed
  events are closed, and their clients reconnect and reload.
- Channel names are the app's. Per-tenant or per-user channels are a naming choice, such as
  `orders:acme`; access is checked when the stream opens, like any route.

### Shutdown
When the app starts stopping:
- open streams are closed at once, so clients reconnect to another instance instead of holding up
  the drain;
- new streams get 503 with `Retry-After: 1`.

The `http.server.event_streams` gauge counts open streams.

On the JDK engine, the JDK server's `stop` could wait out the whole grace period when a client
closed a keep-alive connection just as stopping began, which an SSE client leaving makes likely.
The engine now counts its own requests and releases the server once they have finished.

### Around the app
- **Metadata:** a stream route has `"events": true`. The OpenAPI builder describes its 200 as
  `text/event-stream` and adds the 503. `marlin routes` shows `-> event stream`.
- **TypeScript client:** `api.orders.live({ shop }, { onEvent, onOpen, onError })` returns a
  subscription with `close()`. It streams with fetch, so the client's headers, bearer token and
  token refresh apply, which `EventSource` can't do. It reconnects after the server's `retry:`
  hint or `Retry-After`, with backoff, and sends `Last-Event-ID`. It stops for good on a refusal
  such as 400, 401 or 404. `url(args)` gives the address for a plain `EventSource`. Event
  streams aren't path calls (`api.get(path)`), because those answer once.
- **Tests:** `TestClient.events(path)` returns `TestEvents`. `next()` waits up to 5 s for an
  event, `next(name)` checks its name, and `close()` leaves like a browser tab closing.

## Consequences
- A live feature is a route method and a `publish` call. Nothing to install, and it works across
  instances when the app has Redis.
- Each open stream holds a connection, a request virtual thread and a writer virtual thread.
  Virtual threads make that cheap, but an app with many clients should watch
  `http.server.event_streams` and its engine's connection limit (`marlin.server.max-connections`).
- No delivery guarantee or replay store: an app that must not lose events keeps them (an outbox
  or a table) and replays after `lastEventId()`.

## Not doing
- WebSockets (two-way) here; a later ADR.
- A replay buffer in the framework. Ids and `Last-Event-ID` are passed through, and what to
  replay is the app's.
- An `@Sse` annotation: the `EventStream` parameter already marks the route.
