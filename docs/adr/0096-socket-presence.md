# 0096. Presence: who is in a room, and what they're doing

**Status:** Built · **Date:** 2026-12-30 · **Builds on:** [0069](0069-websockets.md), [0064](0064-server-sent-events.md), [0089](0089-in-process-events.md), [0063](0063-firebase.md)

## Context
ADR 0069 phase 1 gives sockets rooms and `sockets.user(subject)`, so one-to-one and group chat
work. An app can already send `joined` from `@OnOpen` and `left` from `@OnClose`, and forward
`typing` and `status` messages. What it can't do is answer the question every chat screen asks
first: who is here now?

- `sockets.count()` counts this instance only, and nothing lists a room's members.
- `@OnOpen` and `@OnClose` run per connection, not per person. A user with three tabs joins
  three times, and closing one tab says they left while two are still open.
- A page reload closes and reopens the connection within a second, so everyone sees the person
  leave and come back.
- With several instances, each one knows only its own connections. An app that keeps its own
  map of who's online gets a different answer from each instance, and keeps people "online"
  forever when an instance crashes.

Phoenix Presence, Laravel's presence channels and Action Cable solve this in the framework,
because it's the same in every app and easy to get wrong. Quarkus and NestJS leave it to the
app.

## Decision

### P1. A socket opts in with `@Presence`
```java
@Authenticated
@Presence
@Socket("/reading-room")
public class ReadingRoomSocket {

    @OnOpen
    public void entered(SocketSession session, @Query("topic") String topic) {
        session.join("topic:" + topic);
    }
}
```
On a `@Presence` socket, every room tracks its members: who they are, their status, and when
they arrived. The members are accounts (`Principal.subject()`), not connections. Anonymous
callers on a `@Public` socket aren't tracked.

### P2. Marlin sends the changes
Members of a room receive these messages without the app writing a handler:

| Type | When | Data |
| --- | --- | --- |
| `presence.state` | To a connection right after it joins a room | Every member now: `[{subject, status, since}]` |
| `presence.joined` | An account's first connection joins the room | `{room, subject, status, since}` |
| `presence.left` | An account's last connection leaves the room | `{room, subject}` |
| `presence.status` | A member's status changes | `{room, subject, status}` |

- `presence.*` is reserved, as `error` is: `@OnMessage("presence.joined")` fails the build.
- A connection that drops and comes back within `marlin.sockets.presence.grace` (5s by default)
  sends neither `left` nor `joined`, so a reload doesn't flicker.
- Only members of a room see its presence. There's no way for a client to list a room it isn't
  in.

### P3. Status
- A client sets its status with `{"type": "presence.status", "data": {"status": "away"}}`, and
  the server with `session.status("busy")`. Marlin handles the message itself.
- `@Presence(statuses = {"online", "away", "busy"})` limits the values; anything else is an
  `error` message with 400. Without the list, a status is any string of up to 32 characters.
  New connections start as the first value, or `online`.
- An account's status is the one set most recently on any of its connections.
- Typing indicators aren't presence: they're short-lived messages the app forwards with
  `sockets.to(room).except(session)`. The docs show the pattern, with a client-side timeout.

### P4. Reading presence on the server
- `sockets.members(room)` gives `List<Member>` (`subject`, `status`, `since`, `connections`)
  across every instance.
- `sockets.online(subject)` says whether an account has any connection to a `@Presence`
  socket, and `sockets.status(subject)` gives its status.
- An app with its own sockets and no chat battery pushes to people who aren't connected with
  the notifications battery's `Delivery.unlessOnline()` (ADR 0101), or by hand:
  `if (!sockets.online(id)) push.send(...)`, with `Push` from Firebase (ADR 0063).
- For "last seen", the app writes the time in `@OnClose`, or in a listener for a
  `PresenceLeft` app event (ADR 0089) that Marlin emits when a member leaves for good.

### P5. Across instances
- Without Redis, presence is kept in the instance, which is right for one instance and for
  tests.
- With Redis, each instance writes its members to a hash per room, keyed by instance and
  connection, and renews its entries with every ping. Changes travel on the app's `Broadcast`.
  An instance that crashes stops renewing, so its members expire within two ping intervals and
  the others send `presence.left` for them.
- `members(room)` reads the hash. It's a snapshot: it can be a ping interval behind after a
  crash, and that's stated.

### P6. Clients, tests and the Dev UI
- The TypeScript client (0069 phase 2) keeps `room.presence`, a map updated from the messages,
  with `onChange`.
- `TestSocket` sees the messages like any other: `next("presence.joined")`. Tests set
  `marlin.sockets.presence.grace` to `0s` to see a leave at once.
- The Dev UI's sockets section (0069 phase 2) lists each room with its members and statuses.

## Not doing
- Message history, unread counts, offline delivery and read receipts. They need tables, and
  belong in a chat battery (`marlin add chat`, ADR 0060's pattern) built on sockets and
  presence, not in the socket module.
- A CRDT or conflict-free shared state for collaborative editing. Presence is who's here, not
  what they're editing.
- Presence for event streams (ADR 0064). A stream only listens, so it isn't "in" anything.

## Phases
1. P1 to P4 in one instance, with `TestSocket` support. This ships with ADR 0069 phase 2.
2. P5 on Redis.
3. The TypeScript client's `room.presence` and the Dev UI section, with ADR 0069 phase 2's.

## Consequences
- Chat screens get an accurate member list, once per person, in every app, without each one
  building it.
- Presence is opt-in, so sockets without it pay nothing.
- With Redis, every ping on a `@Presence` socket also renews a Redis entry. That's a write per
  connection every 30 seconds by default.
- Members can stay listed for up to two ping intervals after a crash.

## As built (2026-12-30)
- All three phases were built together, before launch, with ADR 0069 phase 2.
- P5 changed: instead of a Redis hash per room, each instance gossips on the app's `Broadcast`
  (channel `marlin.sockets.presence`), which is Redis with marlin-redis and the process without
  it. An instance sends its changes as they happen, for the rooms and accounts they touch, and a
  snapshot of everything it has once per ping interval. Each instance merges what it hears, and
  forgets an instance it hasn't heard from for two ping intervals and a second, telling its
  rooms those members left. A shutting-down instance says so, and a gap in the broadcast makes
  the others ask for snapshots. This needs no Redis data structure and works the same without
  Redis, at the cost of a broadcast message per change and per instance per ping interval.
- Each instance applies the grace period to its own view, so a member who moves to another
  instance within the grace doesn't leave.
- `presence.state` carries the room as well as its members, `{room, members}`, since a
  connection can be in several rooms.
- The `PresenceLeft` app event became `sockets.onOffline(listener)`, so marlin-sockets doesn't
  depend on marlin-events. It runs once, on the instance the account was last connected to,
  when its last connection to a `@Presence` socket closes and it doesn't come back within the
  grace. `sockets.status(subject)` gives the account's status.
- A new connection takes the account's current status, if it has one, instead of the first
  status: opening a tab doesn't undo `busy`.
- `presence.status` from a client on a socket without `@Presence` is an unknown type (404), and
  `session.status(...)` there throws. `@Presence` with `@OnText` fails the build.
- `marlin.sockets.presence.grace` is 0s to 1m.

