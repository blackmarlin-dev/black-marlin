# 0069. WebSockets: two-way connections between browsers and an app

**Status:** In progress: phase 2 of 3 built · **Date:** 2026-12-29 · **Builds on:** [0013](0013-two-engines-and-protocols-on-helidon.md), [0015](0015-security-deny-by-default.md), [0033](0033-typescript-client.md), [0064](0064-server-sent-events.md), [0066](0066-marlin-gateway.md), [0076](0076-trace-context.md), [0081](0081-generated-json-codecs.md)

## Context
Server-sent events (ADR 0064) push from the server to a browser. Some apps need both directions on
one connection: chat, collaborative editing, live games, presence, a trading screen that changes
its subscriptions as the user scrolls. That's what WebSockets are for.

NestJS has `@WebSocketGateway` with `@SubscribeMessage` handlers, on socket.io or `ws`. Spring has
`WebSocketHandler`, or STOMP with `@MessageMapping`. Both leave the hard parts to the developer:
- who may connect, given that browsers can't set an `Authorization` header on the upgrade;
- cross-site WebSocket hijacking, since browsers send cookies on cross-origin upgrades;
- what happens when a client reads more slowly than the server sends;
- sending to a room when its members are connected to different instances.

Between services, WebSockets are rarely the right tool. gRPC streams (ADR 0037) are typed, have
deadlines and flow control, and Kafka (ADR 0036) is durable. This ADR is about browsers and other
clients of an app. It gives Java a client too, for tests and for the rare service that has to talk
to a WebSocket API.

## Decision

### WS1. A socket is a class with message methods
```java
@Authenticated
@Socket("/chat")
public class ChatSocket {

    private final Sockets sockets;

    public ChatSocket(Sockets sockets) {
        this.sockets = sockets;
    }

    @OnOpen
    void joined(SocketSession session, @Query("room") String room) {
        session.join("room:" + room);
    }

    @OnMessage("say")
    void say(SocketSession session, Say message) {
        sockets.to(session.rooms()).send("said", new Said(session.user().id(), message.text()));
    }

    @OnClose
    void left(SocketSession session, CloseReason reason) {
    }
}
```
- Messages are JSON envelopes, `{"type": "say", "data": {...}}`, sent to the method for that type.
  The data is read into the method's record with the generated codecs (ADR 0081). A type no method
  takes is answered with an error message, and the connection stays open.
- `@OnText` and `@OnBinary` take raw frames for apps with their own protocol.
- The processor finds the methods and generates the dispatch: no reflection, and the build fails
  for two methods on one type, a parameter it can't supply, or a socket without access.

### WS2. Who may connect
- Access annotations work as on controllers (ADR 0015): a socket without one stops the build. They
  are checked at the upgrade, and on each `@OnMessage` method that has its own.
- A browser connects with its cookie session (with the `Origin` check below), or with a short-lived
  ticket from `POST /_marlin/socket-ticket`, passed as `?ticket=`. Tickets are single-use and expire
  in 30 seconds, so they're useless in logs. Other clients send `Authorization` as usual.
- The `Origin` header must be one of the app's CORS origins, or the upgrade is refused. This stops
  cross-site WebSocket hijacking, where another site's page connects with the user's cookies.
- When the caller's token expires, the connection is closed with code 4401, so the client signs in
  again and reconnects.

### WS3. Limits
- Each connection has a bounded send queue. A client that falls behind is closed with 1013 instead
  of the server buffering for it without end.
- A largest message size (64KB by default) and a message rate per connection. Over either, the
  connection is closed with 1009 or 1008.
- Ping and pong frames notice a client that's gone; idle connections are closed after
  `marlin.sockets.idle-timeout`.
- On shutdown, connections are closed with 1001 (going away), so clients reconnect to another
  instance.

### WS4. Rooms across instances
- `session.join(room)` and `sockets.to(room).send(type, data)`. Sends travel between instances on
  the app's `Broadcast`, as `EventChannels` does: within the process by default, or through Redis
  with marlin-redis.
- Delivery is best effort. Work that must happen goes through the queue or Kafka, not a socket.

### WS5. Engines
The Helidon engine serves sockets. The JDK engine has no WebSocket support, so an app with a
`@Socket` on it stops at startup, naming the Helidon engine. The engine contract tests in
`tests/engines` gain the upgrade, limits and close codes.

### WS6. Clients and tests
- The TypeScript client (ADR 0033) gets a typed socket for each `@Socket`: `send("say", {...})`
  and `on("said", ...)`, with reconnects and a fresh ticket each time.
- `TestClient.socket("/chat")` in tests; `SocketClient` in marlin-client, on `java.net.http`'s
  WebSocket, for the rare service that needs one.

### WS7. The gateway, metadata and the Dev UI
- marlin-gateway proxies WebSocket upgrades (ADR 0066, GW6), checking access at the upgrade.
- Sockets go into `marlin-metadata.json` (path, message types, access), so the CLI, `marlin routes`
  and the TypeScript client see them. An AsyncAPI document can come from it later.
- A Dev UI section shows open connections, rooms and recent messages in development.
- The upgrade continues the caller's trace (ADR 0076), and each message is handled under it.

## Not doing
- socket.io compatibility: it's a protocol of its own, with long-polling fallbacks every browser
  now does without.
- STOMP. Messages are typed JSON envelopes, or raw frames for apps that bring their own protocol.
- Guaranteed delivery or replay: use Kafka or the queue, and let the socket say something changed.
- WebSockets over HTTP/2 (RFC 8441), until browsers and proxies agree on it.

## Phases
1. WS1 to WS3, WS5 and WS6's TestClient: server sockets on Helidon with access, tickets, origin
   checks and limits.
2. WS4 rooms across instances, the TypeScript client, metadata and the Dev UI section, with
   presence (ADR 0096).
3. The gateway proxying sockets (with ADR 0066 phase 4), and `SocketClient`.

## Consequences
- Two-way features don't need a second framework or a socket.io server beside the app.
- Access, origin and backpressure rules are on by default, the same as for HTTP routes.
- Apps that need sockets run on the Helidon engine.
- A room message can be lost when an instance or Redis fails. That's stated, and durable work goes
  elsewhere.

## As built (phase 1, 2026-12-29)
- `marlin-sockets` (`marlin add websockets`) serves `@Socket` classes on the Helidon engine. They
  are listed in a module's `controllers`, and `Sockets` can be injected anywhere. The JDK engine
  refuses to start an app that has the module, naming the fix.
- WS4 was built in this phase too: `sockets.to(rooms)`, `sockets.user(subject)` (every connection
  of one account), `sockets.everyone()` and `.except(session)` travel on the app's `Broadcast`, so
  they reach other instances when the app has Redis.
- `@Query` and `@Header` are read only by `@OnOpen`, as `String` (required: missing is a 400 at
  the upgrade) or `Optional<String>`. Socket paths are fixed; path parameters can come later.
- `@OnMessage` data is a record (validated as a `@Body` is) or a `String`. Generic types, arrays
  and primitives fail the build. Handler methods must be public when the socket is in another
  package than its module, since the wiring is generated in the module's package.
- `@UseGuards` on the class runs at the upgrade. Interceptors, `@RateLimit`, `@Idempotent`,
  `@QueryBudget` and `@SecondFactor` don't apply to socket methods, and the build says what to
  use instead. `@Permission(rule = ...)` needs a request, so it fails the build on a socket.
- A refused upgrade is answered over HTTP with a problem body (401 with `WWW-Authenticate`, 403 or
  400); a plain GET to the path is a 426. An exception in `@OnOpen` closes with 4000 plus its
  status, or 1011 for a 5xx.
- The `Origin` check allows the app's own host and `marlin.cors.origins`. With `*`, other origins
  may connect only without a `Cookie` header.
- Tickets are kept in memory on the instance that issued them, so behind a load balancer the
  ticket request and the upgrade need sticky sessions, or the app uses cookies. Shared tickets
  can come with Redis later. `marlin.sockets.ticket-lifetime` sets their life (30s, up to 5m).
- Settings: `marlin.sockets.max-message-size` (64KB), `max-messages-per-second` (50),
  `send-queue` (256), `ping-interval` (30s; it must be shorter than `marlin.server.idle-timeout`),
  `idle-timeout` (30m, counting messages either way) and `ticket-lifetime`.
- A single frame over the size limit is refused by Helidon itself, with its reason "Payload too
  large"; a message joined from fragments gets Marlin's "Message over 64KB". Both close with 1009.
- The example in WS1 calls `session.user().subject()`: `Principal` has a subject, not an id.
- `TestClient.socket(path)` returns a `TestSocket` (`send`, `next(type)`, `closed()`, `Rejected`
  with the status). The engine contract tests cover the upgrade, the 1009 close and 426.
- Left for phase 2: the TypeScript client, `marlin-metadata.json`, the Dev UI section and trace
  context on the upgrade. Phase 3: the gateway and `SocketClient`.

## As built (phase 2, 2026-12-30)
- `marlin-metadata.json` gains `sockets`: each socket's path, class, module, access, query and
  header values, the messages it takes (with their data and own access), what it sends, whether
  it takes raw frames, and its presence statuses. `marlin routes` lists them as `WS` rows. The
  OpenAPI document leaves them out; an AsyncAPI one can come later.
- `@Sends(type, data)`, repeatable, declares what a socket sends. It does nothing at run time;
  the TypeScript client types its handlers from it, and the Dev UI lists it. `presence.*` and
  `error` can't be listed, and `data` is a record or `String`.
- The TypeScript client gets `api.sockets.<name>(args, options)`, named after the class without
  `Socket`, returning a socket typed both ways (`send`, `on`, `sendRaw`, `onRaw`, `onState`,
  `onClose`, `close`, `presence`). It reconnects with backoff up to 30 seconds, at once with a
  new ticket on 4401, and stops on 1000, 1003, 1007 to 1010 and 4400 to 4499. With `auth` set it
  asks for a ticket before each connection, and connects without one when that answers 401.
  Messages sent while connecting wait (up to 1,000). `identityChanged()` reconnects open sockets.
- Each message, and `@OnOpen` and `@OnClose`, runs as a new span whose parent is the upgrade
  request's span: the connection keeps the upgrade's `traceparent` and each call continues it.
- In development (`marlin.dev.enabled`), `/_marlin/api/sockets` serves each socket, this
  instance's connections (subject, rooms, message counts, queue), rooms with their presence
  members, and the last 100 messages in and out, cut at 300 characters. The Dev UI's
  **WebSockets** section shows them.
- `TestSocket.waitFor(type)` skips other messages, for sockets that send things a test isn't
  about, such as presence.
- Presence (ADR 0096) was built with this phase.

