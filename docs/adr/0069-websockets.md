# 0069. WebSockets: two-way connections between browsers and an app

**Status:** Proposed, after launch · **Date:** 2026-12-29 · **Builds on:** [0013](0013-two-engines-and-protocols-on-helidon.md), [0015](0015-security-deny-by-default.md), [0033](0033-typescript-client.md), [0064](0064-server-sent-events.md), [0066](0066-marlin-gateway.md), [0076](0076-trace-context.md), [0081](0081-generated-json-codecs.md)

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
2. WS4 rooms across instances, the TypeScript client, metadata and the Dev UI section.
3. The gateway proxying sockets (with ADR 0066 phase 4), and `SocketClient`.

## Consequences
- Two-way features don't need a second framework or a socket.io server beside the app.
- Access, origin and backpressure rules are on by default, the same as for HTTP routes.
- Apps that need sockets run on the Helidon engine.
- A room message can be lost when an instance or Redis fails. That's stated, and durable work goes
  elsewhere.
