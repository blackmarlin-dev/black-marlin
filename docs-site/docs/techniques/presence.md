---
title: Presence (who's online)
---

# Presence

A chat screen first asks who is here now, and whether they're away. Presence answers that for
the rooms of a [WebSocket](websockets.md): Marlin keeps each room's members, tells everyone in
the room as people arrive, leave and change status, and answers the same on every instance.

Members are accounts, not connections. Someone with three tabs open is one member, and closing
one tab isn't leaving. A page reload doesn't make them leave and come back either.

## Quick start

Put `@Presence` on a socket. In the shelf app's reading room from
[WebSockets](websockets.md#quick-start):

```java
@Authenticated
@Presence(statuses = {"online", "away", "busy"})
@Sends(type = "shared", data = Shared.class)
@Socket("/reading-room")
public class ReadingRoomSocket {

    @OnOpen
    public void entered(SocketSession session, @Query("topic") String topic) {
        session.join("topic:" + topic);
    }
}
```

That's all the code. A reader who connects gets the room's members:

```json
{"type":"presence.state","data":{"room":"topic:java","members":[
  {"subject":"23f94a5d-...","status":"online","since":"2027-01-04T09:12:03Z"},
  {"subject":"8b1e07c2-...","status":"away","since":"2027-01-04T09:30:41Z"}]}}
```

and everyone already there gets:

```json
{"type":"presence.joined","data":{"room":"topic:java",
  "subject":"5c0d9e11-...","status":"online","since":"2027-01-04T09:41:17Z"}}
```

Readers who aren't signed in, on a `@Public` socket, aren't tracked.

## The messages

Marlin sends these to a room's members on a `@Presence` socket, with no handler to write:

| Type | When | Data |
| --- | --- | --- |
| `presence.state` | To a connection when it joins a room | `room`, and `members`: each `subject`, `status` and `since` |
| `presence.joined` | An account's first connection joins the room | `room`, `subject`, `status`, `since` |
| `presence.left` | An account's last connection has left, and it didn't come back | `room`, `subject` |
| `presence.status` | A member's status changed | `room`, `subject`, `status` |

- A member who comes back within `marlin.sockets.presence.grace` (5 seconds) never left: a
  reload or a network blip sends neither `left` nor `joined`.
- Only a room's members hear about it. A client can't list a room it isn't in.
- `presence.*` types are Marlin's: `@OnMessage("presence.typing")` stops the build.

## Status

A client sets its status with a message, which Marlin handles itself:

```json
{"type": "presence.status", "data": {"status": "away"}}
```

The server sets it with `session.status("busy")`, such as from a message that starts a call.

- `@Presence(statuses = ...)` lists the statuses allowed. Anything else is an `error` message
  with status 400. Without the list, a status is any text of up to 32 characters.
- A new member starts with the first status in the list, or `online`.
- The status belongs to the account: the latest one set on any of its connections wins, and a
  new tab starts with the account's current status instead of resetting it.

## Typing indicators

Typing isn't presence: it lasts a few seconds and needn't be kept. Forward it to the others in
the room:

```java
@OnMessage("typing")
public void typing(SocketSession session) {
    var typing = new Typing(session.user().subject());
    sockets.to(session.rooms()).except(session).send("typing", typing);
}
```

The client sends `typing` at most every few seconds while the user writes, and the others hide
the indicator when they haven't heard one for about five seconds.

## On the server

`Sockets` reads presence on any instance:

| Call | What it gives |
| --- | --- |
| `sockets.members(room)` | The room's members, earliest first: `subject()`, `status()`, `since()` and `connections()` |
| `sockets.online(subject)` | Whether the account has a connection to a `@Presence` socket |
| `sockets.status(subject)` | Its status, or empty when it isn't online |
| `sockets.onOffline(listener)` | Runs when an account's last connection closes and it doesn't come back within the grace |

Use `online` to reach people who aren't connected another way, such as a push notification for
a message they'd otherwise miss.

`onOffline` is the place to save when someone was last seen. Any provider can register one in
its constructor:

```java
package com.example.shelf.bookmarks;

import dev.blackmarlin.sockets.Sockets;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** When each reader was last in a reading room. */
public class LastSeen {

    private final Map<String, Instant> seen = new ConcurrentHashMap<>();

    public LastSeen(Sockets sockets) {
        sockets.onOffline(reader -> seen.put(reader, Instant.now()));
    }

    public Optional<Instant> of(String reader) {
        return Optional.ofNullable(seen.get(reader));
    }
}
```

An app that keeps it would save it with a repository instead. The listener runs on a background
thread of the instance the account was last connected to, so it should return quickly. It's
best effort: an instance that crashes runs nothing.

## Across instances

Each instance tells the others about its members on the app's broadcast: within the process by
default, or through Redis with `marlin add redis`. It sends each change as it happens, and
everything it has once per ping interval (30 seconds), so an instance that missed a message
catches up. An instance that crashes stops sending; after two ping intervals and a second, the
others forget its members and tell their rooms they left.

So `members(room)` can show someone for up to about a minute after their instance crashed. A
normal shutdown tells the others at once.

## In the browser

The [TypeScript client](../apis/typescript-client.md#websockets) keeps each room's members from
these messages:

```ts
const room = api.sockets.readingRoom({ topic: "java" });
room.presence.onChange((name, members) => showReaders(members));
room.presence.setStatus("away");
```

`setStatus` takes only the statuses the socket lists, checked by TypeScript.

## Testing

Presence messages are messages like any other. Set the grace to `0s` in
`src/main/resources/application-test.yml`, so a leave is sent at once:

```yaml
marlin:
  sockets:
    presence:
      grace: 0s
```

```java
@Test
void theRoomSeesWhoIsHere(TestClient client) {
    var lea = signedIn(client, "lea3@room.test");
    var sam = signedIn(client, "sam3@room.test");

    try (TestSocket leas = lea.socket("/reading-room?topic=java")) {
        leas.next("presence.state");
        try (TestSocket sams = sam.socket("/reading-room?topic=java")) {
            var state = sams.next("presence.state").data(Map.class);
            assertEquals(2, ((List<?>) state.get("members")).size());
            var joined = leas.next("presence.joined").data(Map.class);
            assertEquals("online", joined.get("status"));

            sams.send("presence.status", Map.of("status", "away"));
            var status = leas.next("presence.status").data(Map.class);
            assertEquals("away", status.get("status"));
        }
        var left = leas.next("presence.left").data(Map.class);
        assertEquals("topic:java", left.get("room"));
    }
}
```

In tests about something else, `waitFor(type)` skips the presence messages that come first:
`sams.waitFor("shared")`.

## In development

The Dev UI's **WebSockets** section at `/_marlin` lists each room with its members, their
statuses and how many connections each has.

## Coming from Phoenix, Laravel or socket.io

| Elsewhere | Black Marlin |
| --- | --- |
| Phoenix `Presence.track` and `presence_diff` | `@Presence`, with `presence.joined`, `left` and `status` |
| Laravel presence channels, `here` / `joining` / `leaving` | `presence.state`, `presence.joined`, `presence.left` |
| socket.io: a map of who's connected, kept by the app | Kept by Marlin, per account, across instances |

## When it fails

**A `presence.*` message type**:

```text
error: @OnMessage("presence.typing") on ReadingRoomSocket.typing uses a
  presence.* type, which Marlin keeps for presence (ADR 0096). Name the
  message type differently, such as @OnMessage("typing").
```

**A status the socket doesn't list** is an `error` message to that client, with status 400,
`replyTo` `presence.status` and the message:

```text
A status on /reading-room is one of online, away, busy, not "asleep".
```

**`@Presence` with `@OnText`** stops the build, since clients set their status with JSON
envelopes.

**Members who stay listed after their instance stopped** were on an instance that crashed or
lost Redis. They leave within two ping intervals; lower `marlin.sockets.ping-interval` to make
that sooner.

## Related pages

- [WebSockets](websockets.md): sockets, rooms and access
- [TypeScript client](../apis/typescript-client.md#websockets): `room.presence` in the browser
- [Redis](../data/redis.md): presence across instances
