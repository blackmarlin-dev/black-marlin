---
title: WebSockets
---

# WebSockets

A WebSocket keeps one connection open between a browser and the app, and messages go both ways
on it. Chat, presence, a shared editor or a trading screen that changes what it watches as the
user scrolls need that. When only the server talks, use
[server-sent events](server-sent-events.md) instead: they're plain HTTP and work on both
engines.

Marlin's sockets are classes with a method for each message type. Who may connect is checked as
for routes, other sites' pages can't connect with your users' cookies, and a client that reads
too slowly is closed instead of filling the app's memory. [Presence](presence.md) keeps who is
in each room, and the [TypeScript client](../apis/typescript-client.md#websockets) gets a typed
socket for each class.

## Quick start

```bash
marlin add websockets
```

This adds `marlin-sockets`, which runs on the Helidon engine. In the shelf app from
[First steps](../introduction/first-steps/index.md), readers of one topic share links as they
find them:

```java
package com.example.shelf.bookmarks.controller;

import com.example.shelf.bookmarks.dto.ShareRequest;
import com.example.shelf.bookmarks.dto.Shared;
import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.sockets.CloseReason;
import dev.blackmarlin.sockets.OnClose;
import dev.blackmarlin.sockets.OnMessage;
import dev.blackmarlin.sockets.OnOpen;
import dev.blackmarlin.sockets.Socket;
import dev.blackmarlin.sockets.SocketSession;
import dev.blackmarlin.sockets.Sockets;

/** Readers in one topic share links as they find them. */
@Authenticated
@Socket("/reading-room")
public class ReadingRoomSocket {

    private final Sockets sockets;

    public ReadingRoomSocket(Sockets sockets) {
        this.sockets = sockets;
    }

    @OnOpen
    public void entered(SocketSession session, @Query("topic") String topic) {
        session.join("topic:" + topic);
    }

    @OnMessage("share")
    public void share(SocketSession session, ShareRequest link) {
        var shared = new Shared(session.user().subject(), link.url(), link.title());
        sockets.to(session.rooms()).send("shared", shared);
    }

    @OnClose
    public void left(SocketSession session, CloseReason reason) {
        sockets.to(session.rooms()).send("left", session.user().subject());
    }
}
```

The message is a record, checked like a request body:

```java
public record ShareRequest(
    @NotBlank
    @Pattern(regexp = "https?://\\S+", message = "must start with http:// or https://")
    String url,
    @NotBlank @Size(max = 200) String title) {
}
```

List the socket in a module's `controllers`, beside the module's routes:

```java
@Module(
    imports = DatabaseModule.class,
    controllers = {BookmarksController.class, ReadingRoomSocket.class},
    providers = {BookmarksService.class, BookmarksRepository.class},
    exports = BookmarksService.class
)
public final class BookmarksModule {
}
```

A browser page connects and sends JSON envelopes, `{"type": ..., "data": ...}`:

```js
const room = new WebSocket(`wss://${location.host}/reading-room?topic=java`);
room.onmessage = (event) => {
  const message = JSON.parse(event.data);
  if (message.type === "shared") showLink(message.data);
};
room.onopen = () => room.send(JSON.stringify({
  type: "share",
  data: { url: "https://openjdk.org/projects/loom", title: "Loom" },
}));
```

Everyone in the topic, the sender too, receives:

```json
{"type":"shared","data":{"by":"23f94a5d-...","url":"https://openjdk.org/...",
  "title":"Loom"}}
```

## A socket class

- `@OnOpen` runs when a client connects. It can take the `SocketSession` and the upgrade
  request's `@Query` and `@Header` values, as `String` or `Optional<String>`. A `String` one is
  required: without `?topic=`, the connection is refused with 400.
- `@OnMessage("share")` takes messages whose `type` is `share`. Its parameters are the session
  and the message's data: a record, read and validated like a `@Body`, or a `String`. A method
  can take neither and just react to the type.
- `@OnClose` runs once, however the connection ended, with the `CloseReason` (`code()` and
  `reason()`). The connection has left its rooms by then, and `session.rooms()` still lists
  them.
- `@OnText` and `@OnBinary` take raw frames instead, for clients with a protocol of their own.
  A socket has either `@OnText` or `@OnMessage` methods, not both.
- Handler methods return `void` and answer with `session.send(type, data)`. They're `public`,
  unless the socket is in the same package as its module.
- The socket is a provider like any other: inject what it needs in its constructor.

`SocketSession` is the connection:

| Method | What it does |
| --- | --- |
| `send(type, data)` | Sends `{"type": type, "data": data}` to this client; `sendText` and `sendBinary` send raw frames |
| `join(room)` / `leave(room)` / `rooms()` | Rooms this connection is in; it leaves them when it closes |
| `user()` / `caller()` | Who connected; `caller()` is empty on a `@Public` socket nobody signed in to |
| `query(name)` / `header(name)` | The request that opened the connection |
| `attribute(name)` / `attribute(name, value)` | Values kept with the connection, such as what the client is looking at |
| `close()` / `close(code, reason)` | Closes it; use codes 4000 to 4999 for the app's own reasons |

Sends are queued and written by the connection's own virtual thread, so a handler never waits
for a slow client. A session is safe to use from any thread.

## Errors in a message

A message that fails is answered with an `error` message, and the connection stays open. An
invalid link gets each field that's wrong:

```json
{"type":"error","data":{"replyTo":"share","status":400,"message":"The data isn't valid.",
  "errors":[{"field":"url","message":"must start with http:// or https://"},
  {"field":"title","message":"must not be blank"}]}}
```

- A type no method takes is a 404: `/reading-room doesn't take comment messages. It takes
  share.`
- Text that isn't a JSON envelope is a 400.
- An `HttpStatusException` from a handler, or an exception with an
  [error mapping](../overview/errors.md#your-own-exceptions), gives its status and message, as a route's would.
- Any other exception is a 500 with `Something went wrong.`, logged with its stack trace. Dev
  mode sends the exception too.
- An exception in `@OnOpen` closes the connection with 4000 plus the status, such as 4403, or
  with 1011 for a failure.

## Rooms and sending from anywhere

Inject `Sockets` to send to connections other than the one a message came in on:

| Call | Who receives it |
| --- | --- |
| `sockets.to("topic:java").send(type, data)` | Every connection in the room; `to(session.rooms())` for several |
| `sockets.user(subject).send(type, data)` | Every connection of one signed-in account, such as each of their tabs |
| `sockets.everyone().send(type, data)` | Every connection to every socket |
| `.except(session)` | Leaves one connection out, such as the sender |
| `sockets.count()` | Connections open on this instance |

Any provider can inject it. A service that saves a bookmark can tell the owner's other tabs:

```java
sockets.user(bookmark.ownerId()).send("bookmark.saved", bookmark);
```

Rooms work across instances. When the app has Redis (`marlin add redis`), a send on one instance
reaches room members connected to any of them; without Redis, those on the same instance.
Delivery is best effort, as with event streams: work that must happen goes through a
[queue](queues.md) or [Kafka](../microservices/kafka.md), and the socket says that something
changed.

## Typed messages and the TypeScript client

`@Sends` lists what a socket sends, with the record its data is. It changes nothing at run time:
the TypeScript client types its handlers from it, and the Dev UI lists it.

```java
@Authenticated
@Sends(type = "shared", data = Shared.class)
@Socket("/reading-room")
public class ReadingRoomSocket {
```

`marlin ts-client` then writes a socket for each class, typed both ways from `@OnMessage` and
`@Sends`:

```ts
const room = api.sockets.readingRoom({ topic: "java" });
room.on("shared", (link) => showLink(link.url, link.title));
room.send("share", { url: "https://dev.java", title: "dev.java" });
```

It reconnects when the connection drops, and gets a fresh
[ticket](#who-may-connect) for each connection when the client signs in. See
[TypeScript client](../apis/typescript-client.md#websockets).

## Who may connect

Access rules work as on controllers, and are checked when the client connects:

- A socket without `@Public`, `@Authenticated`, `@Roles` or `@Permission` stops the build,
  unless the root module sets a default.
- `@Roles` or `@Permission` on an `@OnMessage` method is checked on each of its messages. A
  caller without them gets an `error` message with status 403, and stays connected.
- `@UseGuards` on the class runs at the upgrade, after the access rule.
- A refused connection is answered over HTTP before it opens: 401 with `WWW-Authenticate`, 403
  or 400, with a problem body naming the fix.
- When the caller's token expires, the connection is closed with 4401. The client signs in
  again, or refreshes, and reconnects.

Clients other than browsers send `Authorization: Bearer ...` on the upgrade. Browsers can't set
headers on a WebSocket, so they sign in one of two ways.

**With a session cookie.** The browser sends the cookie on the upgrade, and the `Origin` check
below keeps other sites out.

**With a ticket.** A page that holds a token asks for a ticket first and passes it in the
address:

```js
const res = await fetch("/_marlin/socket-ticket", {
  method: "POST",
  headers: { Authorization: `Bearer ${accessToken}` },
});
const { ticket } = await res.json();
const room = new WebSocket(
  `wss://${location.host}/reading-room?topic=java&ticket=${ticket}`);
```

```json
{"expiresIn":30,"ticket":"060kS1YxRGJrQuj7Z3E0OT4SeW4fgwQ9UxBPA_Kh4aA"}
```

A ticket works once and expires after 30 seconds, so one that ends up in a proxy's log is
useless. Ask for a new one for each reconnect. Tickets are kept in the instance that issued
them, so behind a load balancer, keep the ticket request and the upgrade on one instance with
sticky sessions, or use cookies.

### Other sites' pages

Browsers send cookies on a WebSocket upgrade from any page, so a page on another site could
connect as your signed-in user. Marlin refuses an upgrade whose `Origin` isn't the app's own
host, or one of `marlin.cors.origins` ([CORS](../security/cors-and-headers.md)):

```text
403 A page on https://elsewhere.example may not connect. If it's your site,
  add it to marlin.cors.origins.
```

With `marlin.cors.origins: "*"`, other sites may connect only without cookies: by ticket or
header.

## Limits

| Setting | Default | What it does |
| --- | --- | --- |
| `marlin.sockets.max-message-size` | `64KB` | A larger message closes the connection with 1009 |
| `marlin.sockets.max-messages-per-second` | `50` | More from one connection closes it with 1008 |
| `marlin.sockets.send-queue` | `256` | Messages waiting for one client. A client this far behind is closed with 1013 |
| `marlin.sockets.ping-interval` | `30s` | Pings each client; one that doesn't answer for two intervals is dropped. Keep it below `marlin.server.idle-timeout` |
| `marlin.sockets.idle-timeout` | `30m` | Closes a connection with no messages either way for this long |
| `marlin.sockets.ticket-lifetime` | `30s` | How long a ticket lasts, up to 5 minutes |
| `marlin.sockets.presence.grace` | `5s` | How long a [presence](presence.md) member may be gone before the room is told they left |

When the app stops, every connection is closed with 1001 (going away), so clients reconnect to
another instance.

The close codes a client can see:

| Code | Why |
| --- | --- |
| 1000 | Closed normally, by either side, or idle for `idle-timeout` |
| 1001 | The app is shutting down |
| 1006 | The client stopped answering pings, or the network went |
| 1008 | Over `max-messages-per-second` |
| 1009 | A message over `max-message-size` |
| 1011 | `@OnOpen` failed |
| 1013 | The client read too slowly |
| 4401 | The caller's token expired |
| 4000 + status | `@OnOpen` threw an `HttpStatusException`, such as 4403 |

## In development

The Dev UI's **WebSockets** section at `/_marlin` lists each socket with who may connect and the
messages it takes and sends, the connections open on this instance with their rooms and message
counts, each room's members, and the last 100 messages either way.

Each message is handled as a new span in the trace of the request that opened the connection,
so its logs carry the same trace id as the upgrade's (see [Tracing](tracing.md)).

## Testing

`TestClient.socket(path)` connects as the client does, with its headers, and `next(type)` waits
up to 5 seconds for a message of that type:

```java
package com.example.shelf.bookmarks.controller;

import static com.example.shelf.bookmarks.controller.BookmarksControllerTest.signedIn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.example.shelf.AppModule;
import com.example.shelf.bookmarks.dto.Shared;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestSocket;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class ReadingRoomSocketTest {

    @Test
    void everyoneInTheTopicSeesASharedLink(TestClient client) {
        var lea = signedIn(client, "lea@room.test");
        var sam = signedIn(client, "sam@room.test");

        try (TestSocket leas = lea.socket("/reading-room?topic=java");
             TestSocket sams = sam.socket("/reading-room?topic=java")) {
            var loom = Map.of("url", "https://openjdk.org/loom", "title", "Loom");
            leas.send("share", loom);

            Shared seen = sams.next("shared").data(Shared.class);
            assertEquals("Loom", seen.title());
        }
    }

    @Test
    void aBadLinkIsAnsweredAndTheConnectionStaysOpen(TestClient client) {
        var lea = signedIn(client, "lea2@room.test");

        try (TestSocket room = lea.socket("/reading-room?topic=java")) {
            room.send("share", Map.of("url", "openjdk.org", "title", "Loom"));

            var error = room.next("error").data(Map.class);
            assertEquals(400L, error.get("status"));
            room.send("share", Map.of("url", "https://dev.java", "title", "dev.java"));
            assertEquals("dev.java", room.next("shared").data(Shared.class).title());
        }
    }

    @Test
    void theRoomNeedsASignIn(TestClient client) {
        var refused = assertThrows(TestSocket.Rejected.class,
            () -> client.socket("/reading-room?topic=java"));
        assertEquals(401, refused.status());
    }
}
```

- `next()` takes the next message of any type. `nextBinary()` takes a binary one.
- `waitFor(type)` skips other messages until one of `type` comes, such as on a
  [presence](presence.md#testing) socket.
- `closed()` waits for the server to close, and gives the `code()` and `reason()`.
- `client.as(TestUser.of("ada"))` and `client.withHeader("Origin", ...)` connect as someone, or
  from a page, as for HTTP calls.
- JSON numbers in `data()` maps come back as `Long`; `data(SomeRecord.class)` reads a record.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `WebSocketHandler`, or STOMP with `@MessageMapping` | `@WebSocketGateway()` | `@Socket("/path")` |
| `@MessageMapping("/say")` | `@SubscribeMessage("say")` | `@OnMessage("say")` |
| `afterConnectionEstablished` | `handleConnection` | `@OnOpen` |
| `afterConnectionClosed` | `handleDisconnect` | `@OnClose` |
| `SimpMessagingTemplate.convertAndSend` | `server.to(room).emit(...)` | `sockets.to(room).send(...)` |
| A broker relay for several instances | The Redis adapter | Built in when the app has Redis |
| `setAllowedOrigins(...)` | `cors` on the gateway | `marlin.cors.origins`, checked by default |

There's no socket.io or STOMP protocol: messages are JSON envelopes, or raw frames with
`@OnText` and `@OnBinary`.

## When it fails

The build checks socket classes and names the fix.

**No access rule**:

```text
error: ReadingRoomSocket doesn't say who may connect, and sockets are denied
  by default. Add @Public, @Authenticated, @Roles(...) or @Permission(...) to
  ReadingRoomSocket, or @Authenticated to the root module to make signed-in
  callers the app's default.
```

**Two methods for one type**:

```text
error: ReadingRoomSocket takes "share" messages in both share and again. Keep
  one @OnMessage("share").
```

**`@Query` on a message**:

```text
error: ReadingRoomSocket.share takes @Query topic, but only @OnOpen reads the
  request that opened the connection. Read it there, and keep it with
  session.attribute(name, value).
```

**A return value**:

```text
error: ReadingRoomSocket.share returns com.example.shelf.bookmarks.dto.Shared,
  but @OnMessage methods return nothing. Make it void, and answer with
  session.send(type, data).
```

**A method that isn't public**, in another package than its module:

```text
error: ReadingRoomSocket.entered isn't public, and BookmarksModule's generated
  wiring calls it from another package (com.example.shelf.bookmarks). Make it
  public.
```

**A message type listed twice** in `@Sends`:

```text
error: @Sends(type = "shared") on ReadingRoomSocket is listed twice. Name each
  message type the socket sends once, such as @Sends(type = "said", data =
  Said.class).
```

**A socket no module lists** is a warning:

```text
warning: ReadingRoomSocket is a @Socket but no @Module lists it in
  controllers, so clients can't connect to it.
```

At runtime:

**The JDK engine** stops the app at startup:

```text
The JDK engine serves HTTP/1.1 only, so it can't serve WebSockets. WebSockets
  run on the Helidon engine, which marlin-sockets brings: remove
  marlin.server.engine: jdk from the configuration.
```

**A missing `@Query`** refuses the connection with 400:

```text
/reading-room needs ?topic=... to connect: ReadingRoomSocket's @OnOpen takes
  it.
```

**A plain GET** to a socket's path, such as a link opened in a tab, answers 426 with
`Upgrade: websocket`:

```text
/reading-room is a WebSocket. Connect with a WebSocket client, such as new
  WebSocket("wss://<host>/reading-room") in a browser.
```

**A connection that closes with 1006 after about a minute** behind a proxy is usually the
proxy's idle timeout. Pings every 30 seconds keep most proxies open; lower
`marlin.sockets.ping-interval` for one with a shorter timeout.

## Related pages

- [Presence](presence.md): who is in each room, and their status
- [TypeScript client](../apis/typescript-client.md#websockets): typed sockets in the browser
- [Server-sent events](server-sent-events.md): when only the server sends
- [Access rules](../security/access-rules.md): who may connect, and who may send each message
- [CORS and security headers](../security/cors-and-headers.md): `marlin.cors.origins`
- [Servers](../fundamentals/servers.md): the Helidon and JDK engines
- [Redis](../data/redis.md): rooms across instances
