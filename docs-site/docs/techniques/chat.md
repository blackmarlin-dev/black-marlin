---
title: Chat (messages, read receipts, unread counts)
---

# Chat

`marlin add chat` gives an app direct and group conversations, built on
[WebSockets](websockets.md) and [presence](presence.md):

- messages that arrive in order and are stored once, however often a phone on a bad network
  retries;
- the ticks users expect: sent, delivered and read;
- replies, mentions, reactions, edits and deletes, and files;
- threads, pinned messages and search;
- unread counts, and catching up after being offline with one call;
- typing indicators, and who's online in each conversation;
- groups with one owner, any number of admins, and members.

The tables, the socket and the controller are written into your app, as code you own. The parts
that must be right in every app, such as ordering, receipts and sync, are in the marlin-chat
library. Blocking, reports, filters, retention and tenants are on
[Chat moderation](chat-moderation.md).

## Quick start

```bash
marlin add postgres security websockets storage   # any it lacks
marlin add chat
```

```text
Updated build.gradle.kts
Updated src/main/resources/application.yml
Created src/main/resources/db/migration/V6__marlin_chat.sql
Created src/main/java/com/example/shelf/chat/controller/ChatSocket.java
Created src/main/java/com/example/shelf/chat/controller/ChatController.java
Created src/test/java/com/example/shelf/chat/controller/ChatControllerTest.java
Created src/main/java/com/example/shelf/chat/ChatModule.java
Updated src/main/java/com/example/shelf/AppModule.java
```

Run `marlin db sync` as it asks, so the build knows the new tables. `marlin routes` lists 23
chat routes and the socket; some of them:

```text
GET     /chat/conversations            signed in  ChatController.conversations
POST    /chat/conversations/direct     signed in  ChatController.direct
POST    /chat/conversations            signed in  ChatController.group
GET     /chat/conversations/{id}/messages  signed in  ChatController.history
GET     /chat/sync                     signed in  ChatController.sync
WS      /chat                          signed in  ChatSocket
  send, delivered, read, typing, join -> message.sent, message.new, ...
```

`chat/ChatModule` provides `Chat`, which `ChatSocket` and `ChatController` call:

```java
@Provides
static Chat chat(Db db, Sockets sockets, Storage storage,
                 Config config) {
    return Chat.builder(db, sockets).storage(storage)
        .fromConfig(config).build();
}
```

Inject `Chat` to send from your own code too, such as a note when an order ships:

```java
public class OrderNotes {

    private final Chat chat;

    public OrderNotes(Chat chat) {
        this.chat = chat;
    }

    public void shipped(String seller, String buyer, String orderId) {
        var direct = chat.direct(seller, buyer);
        chat.send(seller, direct.id(), new NewMessage(
            "shipped-" + orderId,
            "Your order " + orderId + " is on its way."));
    }
}
```

The client id `shipped-<order>` means a retried job sends the note once.

## Conversations

Every conversation is direct or a group, and every read and send checks that the caller is a
member. Someone who isn't gets the same 404 as for a conversation that doesn't exist: an id alone
gives nothing.

**Direct** conversations have two members, one conversation per pair. Either side asks for it,
and the first ask creates it:

```http
POST /chat/conversations/direct
{"with": "8b1e07c2-..."}
```

**Groups** have a title and roles. The caller who creates one is its owner:

```http
POST /chat/conversations
{"title": "Book club", "members": ["8b1e07c2-...", "c41d9a10-..."]}
```

| Role | Can |
| --- | --- |
| Owner (one per group) | Everything admins can, make and remove admins, hand the group over |
| Admin (any number) | Add and remove members, rename the group |
| Member | Send, read, leave |

Handing the group over is one change: `PATCH /chat/conversations/{id}/members/{account}` with
`{"role": "OWNER"}` makes them the owner and the old owner an admin, so a group never has two
owners or none. An owner who leaves hands it to the earliest admin, or else the earliest member.

Each of these changes is also a message in the conversation, such as `ADDED` with the account it's
about, so every member's history shows who added whom. Someone added later sees messages from
the one that added them, and nothing before.

## Sending messages

Clients send on the socket:

```json
{"type": "send", "data": {"conversationId": "0195...", "clientId": "c-81f2",
  "text": "see you at 6"}}
```

- `clientId` is the client's own id for the message, such as a UUID. A retry with the same one
  gets the stored message back, so a flaky network never doubles a message.
- The server gives each message a sequence number in its conversation, `seq`: 1, 2, 3. It orders
  messages, and a client that sees a gap knows to sync.
- Once the message is stored, the connection that sent it gets `message.sent` with its `id` and
  `seq`, and every member's other connections, the sender's other devices too, get `message.new`.

`POST /chat/conversations/{id}/messages` sends without the socket, with the same `clientId` rule.

## Replies, mentions, reactions and edits

A send can reply to an earlier message and mention members by account:

```json
{"type": "send", "data": {"conversationId": "0195...", "clientId": "c-81f3",
  "text": "Me too", "replyTo": "0195...", "mentions": ["8b1e07c2-..."]}}
```

- **Replies** come with `replyTo`: the quoted message's id, seq, sender and first 200
  characters, as it is now, so a deleted message shows as deleted in every reply to it.
- **Mentions** must be members. Each member's conversation has `mentions`, the unread messages
  that mention them, beside `unread`.
- **Reactions:** `POST .../messages/{messageId}/reactions` with `{"emoji": "🎉"}`, and
  `DELETE .../reactions/{emoji}` to take one back. Members get `message.reaction` with the new
  count, and each message lists its emoji with a count and whether the reader reacted.
- **Edits:** `PATCH .../messages/{messageId}` with new `text`, by the sender, within
  `marlin.chat.edit-window` (15 minutes). Members get `message.edited`, and the message has
  `editedAt`.
- **Deleting for everyone:** `DELETE .../messages/{messageId}`, by the sender within the edit
  window, or by a group's owner or admins at any time. The text, mentions, reactions and files go;
  the message stays as a placeholder with `deletedAt`, so seqs don't move. Members get
  `message.deleted`.
- **Deleting for me:** `POST .../messages/{messageId}/hide` hides it from one account. Its other
  devices get `message.hidden`, and a sync lists it in `hidden`.

Earlier texts of edited and deleted messages are kept in `chat_message_versions` for moderators,
and never sent to members.

## Threads and pins

A send with `thread`, the id of a message in the conversation, is a reply in that message's
thread:

```json
{"type": "send", "data": {"conversationId": "0195...", "clientId": "c-82a0",
  "text": "Typo in line 3", "thread": "0195..."}}
```

- History leaves thread replies out. `GET .../messages?thread=<id>` pages through one thread,
  the same way.
- The thread's first message carries `replies`: how many, when the last came, and how many the
  reader hasn't read. A reply can't start a thread of its own.
- `read` with `thread` moves only the thread's read number, and the account's other connections
  get `thread.read`. Replying reads the thread up to the reply, not the conversation around it.
- Thread replies don't count in the conversation's `unread`, and aren't its `lastMessage`.

`POST .../messages/{messageId}/pin` pins a message, up to 10 per conversation. In a group the
owner and admins pin; in a direct conversation either member can. Members get `message.pinned`
and a `PINNED` note quoting the message, pinned messages have `pinned: true`, and
`GET .../pins` lists them, latest first. `DELETE .../pin` unpins, and deleting a message unpins
it.

## Search

`GET /chat/search?q=budget` finds messages with the words, newest first, 20 or `?limit=` up to
50. `?conversationId=` searches one conversation. Quoted phrases, `or` and `-word` work as in a
web search. It only sees conversations the caller is in, from when they joined, and leaves out
deleted and hidden messages.

Search uses Postgres full-text search without a language, so it works for any language but
doesn't match `budgets` to `budget`. It's off when messages are
[kept encrypted](chat-moderation.md#encryption-at-rest).

## Files

A file is uploaded first, then sent in a message by its id, up to 10 per message:

```http
POST /chat/conversations/{id}/attachments        (multipart, field "file")
→ 201 {"id": "0195...", "name": "plan.pdf", "contentType": "application/pdf",
       "size": 48211, "conversationId": "0195..."}

POST /chat/conversations/{id}/messages
{"clientId": "c-81f4", "text": "The plan", "attachments": ["0195..."]}
```

Files go to the app's [storage](files.md#storage) under `chat/`, checked against
`marlin.chat.attachments.max-size` and `types`. For big files, `POST .../attachments/links`
with the name, type and size gives a signed link the client uploads to directly, without the
file passing through the app; the message checks the file is there when it's sent. That needs
S3, or local storage with a `signing-key`.

`GET /chat/conversations/{id}/attachments/{attachmentId}` serves a file to members who can see
its message, and before it's sent only to whoever uploaded it. Images show in the browser; other
files download. Deleting the message deletes its files.

## Delivered and read

Each member keeps two numbers per conversation: how far their devices have received it, and how
far they've read. They only move forward.

| Tick | Means | The client sends |
| --- | --- | --- |
| Sent | Stored | Nothing: `message.sent` says so |
| Delivered | A device of theirs has it | `delivered` up to a seq, on receipt and after a sync |
| Read | They've seen it | `read` up to a seq, while the conversation is on screen |

As the numbers move, senders get `message.delivered` and `message.read` with how far every other
member has got. In a group, a message is read when every other member has read it, and
`GET /chat/conversations/{id}/messages/{messageId}/receipts` says who has.

Two numbers per member, not a row per message per person, keep receipts cheap in big groups.
They also give the unread count: the conversation's last seq minus the member's read number,
with no counting query. Reading on one device sends `conversation.read` to the others, so their
badges clear too.

Accounts can hide their reads with `PUT /chat/settings` and `{"showReadReceipts": false}`. Their
reads still clear their own unread counts, but others don't see them. As in WhatsApp, someone
who hides theirs doesn't see others' either.

## Offline and sync

A client that reconnects calls `GET /chat/sync?since=<cursor>` and gets what changed across all
its conversations: the conversations, with their unread counts and receipts, and the new
messages. Without `since`, it gets every conversation and a cursor to start from.

```json
{"conversations": [...], "messages": [...], "hidden": [...],
 "cursor": "MTo3NDI...", "more": false}
```

While `more` is true, sync again with the new cursor straight away. A message can come twice
across syncs, so keep one per id: a reaction, edit or delete sends it again. That's the price of never missing one: Postgres commits
transactions in any order, so the cursor starts at the oldest transaction that was still running,
and a message that took a while to commit comes in the next sync instead of being skipped.

History pages back by seq: `GET /chat/conversations/{id}/messages?before=120&limit=50`.

## Typing and presence

`{"type": "typing", "data": {"conversationId": "0195..."}}` reaches the other members as
`chat.typing` at most every 3 seconds per connection. Clients drop it after 5 seconds without
another. Nothing is stored.

`ChatSocket` has `@Presence(statuses = {"online", "away", "busy"})`. Each connection joins the
presence room of its latest 500 conversations, `chat:<id>`, and gets who's online in each, as
[Presence](presence.md) describes. After `conversation.new`, the client sends `join` with the
conversation's id to join its room too. When an account's last connection closes, its last seen
time is saved, and `GET /chat/conversations/{id}/members` shows it.

## Push notifications when away

With [notifications](notifications.md) in the app, members who aren't connected hear about new
messages. `marlin add notifications` writes `chat/ChatNotices` and two notification types,
`chat.message` and `chat.mention`, and passes `ChatNotices` to chat (`marlin add chat` does the
same when notifications came first):

```java title="chat/ChatModule.java"
@Provides
static Chat chat(Db db, Sockets sockets, Storage storage,
                 AppEvents events, Config config,
                 Notifications notifications) {
    return Chat.builder(db, sockets).storage(storage)
        .events(events).fromConfig(config)
        .push(new ChatNotices(notifications)).build();
}
```

After a message commits, each member with no open connection gets a `chat.message`, or a
`chat.mention` when a group message names them:

- It waits `marlin.chat.push-delay` (3 seconds) before it's pushed, so a message read on another
  device in the meantime never buzzes the phone. The inbox has it at once.
- A conversation's messages share the key `chat:<id>`, so its unread messages are one
  notification: "Ada" with "3 new messages".
- Reading the conversation to the end withdraws them from the inbox and from every device.
- Muting a conversation mutes its key: `PUT /notifications/mutes` with
  `{"key": "chat:0195..."}`, and `until` for a time. Mentions have the key
  `chat:<id>:mentions`, so they still arrive.
- Accounts turn either type off, or choose a daily digest, in their notification settings.

Notifications show the account id as the sender's name until you change `name(account)` in
`ChatNotices` to return a display name. `ChatNotices` implements `ChatPush`; to send through
something else, pass your own `ChatPush` to `Chat.builder(...).push(...)`.

## In the browser

`marlin ts-client` types both sides: `api.chat` for the routes and `api.sockets.chat` for the
socket, each message checked against what the server takes and sends. `api.chat.live()` opens
the socket and does the chores every chat client needs: it sends `delivered` as messages
arrive, joins new conversations' rooms, and syncs when it connects and after every reconnect.

```ts
const chat = api.chat.live({
  cursor: localStorage.getItem("chat-cursor") ?? undefined,
  onCursor: (cursor) => localStorage.setItem("chat-cursor", cursor),
});

chat.onSync(({ conversations, messages, hidden }) =>
  store.merge(conversations, messages, hidden));
chat.socket.on("message.new", (message) => store.add(message));
chat.socket.on("message.read", ({ conversationId, upTo }) =>
  store.tick(conversationId, upTo));

chat.socket.send("send", {
  conversationId,
  clientId: crypto.randomUUID(),
  text: "see you at 6",
});
chat.read(conversationId, lastSeqOnScreen);
chat.socket.presence.setStatus("away");
```

The socket reconnects by itself (see
[the TypeScript client](../apis/typescript-client.md#websockets)), and `live()` catches up after
each reconnect.

## Configuration

| Setting | Default | What it does |
| --- | --- | --- |
| `marlin.chat.max-length` | `4000` | The most characters a message's text may have |
| `marlin.chat.max-members` | `1000` | The most members a group may have |
| `marlin.chat.sync-page` | `500` | The most messages one sync answer holds |
| `marlin.chat.edit-window` | `15m` | How long a sender can edit, or delete for everyone |
| `marlin.chat.attachments.max-size` | `25MB` | The largest file a message can carry |
| `marlin.chat.attachments.types` | images, video, audio, PDF, text | The file types messages can carry, such as `image/*` |
| `marlin.chat.rate` | `60` | The most messages an account sends a minute; `0` for no limit |
| `marlin.chat.retention` | none | How long messages are kept, such as `365d` |
| `marlin.chat.purge-every` | `1h` | How often old messages and unsent files are deleted |
| `marlin.chat.encrypt` | `false` | Keep message text encrypted in the database |
| `marlin.chat.tenant-claim` | none | The claim naming the caller's tenant, such as `tenant` |
| `marlin.chat.push-delay` | `3s` | How long a message waits before it's pushed, `0s` to `10m` |

What changes from app to app is in the files `marlin add chat` wrote. `ChatController` is where
you decide who may talk to whom, and `ChatModule` is where filters go.

## Testing

The generated test connects two accounts and checks a message reaches the other once:

```java
@MarlinTest(AppModule.class)
class ChatControllerTest {

    private static final TestUser ADA = TestUser.of("ada");
    private static final TestUser BOB = TestUser.of("bob");

    @Test
    void aMessageReachesTheOtherMember(TestClient client) {
        var id = client.as(ADA)
            .post("/chat/conversations/direct",
                Map.of("with", BOB.subject()))
            .json(Conversation.class).id();
        try (TestSocket ada = client.as(ADA).socket("/chat");
             TestSocket bob = client.as(BOB).socket("/chat")) {
            ada.send("send", Map.of("conversationId", id,
                "clientId", "c-1", "text", "see you at 6"));
            assertEquals(1, ada.waitFor("message.sent")
                .data(MessageSent.class).message().seq());
            assertEquals("see you at 6", bob.waitFor("message.new")
                .data(ChatMessage.class).text());
        }
    }
}
```

`waitFor` skips the presence messages that arrive first. Tests run against Postgres in Docker,
like the rest of the app's tests.

## Coming from Stream, Sendbird or socket.io

| | Stream, Sendbird | socket.io and your own tables | Marlin |
| --- | --- | --- | --- |
| Where messages live | Their servers | Your database | Your database |
| Ordering and retries | Theirs | Yours to write | `seq` and `clientId` |
| Delivered and read | Built in | Yours to write | Two numbers per member |
| Offline catch-up | Their SDK | Yours to write | `GET /chat/sync` |
| Push when away | Built in | Yours to write | Through [notifications](notifications.md) |
| Cost | Per user per month | Your servers | Your servers |

Not here yet: reports in an admin screen. End-to-end encryption is planned separately.

## When it fails

**`marlin add chat` before its prerequisites** stops and names the next command, such as:

```text
error: chat sends messages live over a WebSocket. Run `marlin add
  websockets` first, then `marlin add chat`.
```

It asks for `marlin add postgres`, `security` and `storage` the same way.

**A send to a conversation the caller isn't in** is an `error` message to that client, with
status 404 and `replyTo` `send`. Chat doesn't say whether the conversation exists:

```text
There's no conversation 01a2c288-5e9f-760c-b052-f52991c30123.
```

**Text over the limit** is a 400 that names the setting:

```text
The text is 4001 characters; the most is 4000 (marlin.chat.max-length).
```

**A send without `clientId`** is a 400 with `errors` naming the field. Chat needs the id to
store a message once however often the client retries it.

**A member who adds someone to a group** gets a 403:

```text
Only the group's owner and admins add members.
```

**A direct conversation with yourself** is a 400:

```text
A direct conversation needs another account: with is your own.
```

**An edit after the window** is a 403 that names the setting:

```text
Messages can be edited for 15 minutes after they're sent
  (marlin.chat.edit-window), and this one was sent 16 minutes ago.
```

Deleting for everyone after the window points at deleting for yourself instead, with the
`/hide` route.

**A file of a type the app doesn't take** is a 400:

```text
Files of type application/x-msdownload can't be sent here.
  marlin.chat.attachments.types allows image/*, video/*, audio/*,
  application/pdf, text/plain.
```

**A signed upload link from local storage without a signing key** is a 503:

```text
Storage 'files' can't sign URLs without a key. Set
  marlin.storage.files.signing-key to at least 32 random characters.
  Until then, upload files through the app: POST
  /chat/conversations/01a2c2c2-8736-70a8-ada2-fdd3f0477099/attachments.
```

**A reply to a reply in a thread** is a 400 that names the thread's first message:

```text
Message 0195a0c4-2b1e-7c3f-9d2a-6f1e8b0c7d41 is a reply in a thread. Send
  replies to the thread's first message: thread
  0195a0c3-f1d2-7e4b-8a6c-3b9d0e2f1a57.
```

**An eleventh pin** is a 409:

```text
The conversation has 10 pinned messages, the most. Unpin one first:
  DELETE /chat/conversations/0195a0c3-f1d2-7e4b-8a6c-3b9d0e2f1a57/messages/
  <messageId>/pin.
```

**A `since` the app didn't give**, such as one edited by hand, is a 400:

```text
The sync cursor isn't one this app gave. Send the cursor from the last
  sync, or sync without one to get every conversation and a new cursor.
```

## Related pages

- [Chat moderation](chat-moderation.md): blocks, reports, filters, retention and tenants
- [WebSockets](websockets.md): the socket chat runs on
- [Presence](presence.md): who's online, and their status
- [Files](files.md): the storage chat keeps files in
- [Notifications](notifications.md): how chat's pushes are sent, muted and gathered
- [The TypeScript client](../apis/typescript-client.md): `api.chat` and `api.sockets.chat`
