# 0099. A chat battery: conversations, history, delivered and read

**Status:** Built · **Date:** 2026-12-30 · **Builds on:** [0021](0021-files-streamed-bodies-uploads-and-storage.md), [0060](0060-batteries.md), [0063](0063-firebase.md), [0069](0069-websockets.md), [0089](0089-in-process-events.md), [0096](0096-socket-presence.md), [0098](0098-admin-screen.md), [0101](0101-notifications-battery.md)

## Context
Sockets (ADR 0069) carry messages while both sides are connected, and presence (ADR 0096) says
who's there. A chat feature needs much more, and every team builds the same parts:
- history that survives reconnects, with paging;
- a message that's "sent" only once it's stored, "delivered" once the other person's device has
  it, and "read" once they've seen it, the ticks users now expect;
- unread counts, and catching up on what was missed while offline, with a push notification
  when the person isn't connected at all;
- replies, reactions, edits, deletes, mentions and attachments;
- blocking, reporting and keeping messages only as long as the app should.

Getting this right is mostly about ordering, retries and counting, which are easy to get
subtly wrong. Stream, Sendbird and Twilio Conversations sell it as a service. ADR 0060's
batteries are the place for it: `marlin add chat` writes the tables, routes and socket into the
app, as code the app owns.

## Decision

### CH1. What `marlin add chat` writes
It needs `postgres`, `security` and `websockets`, adds `marlin-chat`, and writes:
- migrations for `chat_conversations`, `chat_members`, `chat_messages`, `chat_reactions` and
  `chat_attachments`;
- `chat/ChatModule.java`, `ChatSocket` at `/chat`, `ChatController` under `/chat` for history
  and conversations, and their tests;
- the TypeScript client's typed `chat` calls and messages (ADR 0033), when `marlin ts-client`
  runs.

The library holds the parts that must be right in every app: ordering, delivery state, unread
counts and sync. The written files hold what apps change: who may talk to whom, what a
conversation's settings are, and what happens after a message is sent.

### CH2. Conversations
- **Direct:** two members, one conversation per pair, found or created by
  `chat.direct(me, them)`.
- **Group:** a title, members with roles (`owner`, `admin`, `member`), and invites, joins,
  leaves and removals, each also a system message in the history.
- Every read and send checks membership. A conversation's id alone gives nothing.

### CH3. Messages are ordered, and sent once
- The server gives each message a sequence number in its conversation (`seq`: 1, 2, 3...),
  which orders it and lets a client find a gap.
- The client sends its own id with each message (`clientId`). A retry with the same id returns
  the stored message instead of sending it again, so a flaky network never doubles a message.
- The sender gets `message.sent` with the `clientId`, `id` and `seq` once the message is
  stored. Then every member's connections get `message.new`.

### CH4. Sent, delivered and read
Each member has two numbers per conversation: `deliveredUpTo` and `readUpTo`, the highest `seq`
their devices have received and shown. They only go up.

| State | Means | How it's known |
| --- | --- | --- |
| Sent | Stored on the server | `message.sent` (CH3) |
| Delivered | A device of the recipient has it | Its client sends `chat.delivered` up to a `seq`, on receipt or after a sync |
| Read | The recipient has seen it | Its client sends `chat.read` up to a `seq` when the conversation is on screen |

- The sender's connections get `message.delivered` and `message.read` as those numbers move.
- In a group, a message is delivered or read when every other member has it, and
  `GET /chat/conversations/{id}/messages/{messageId}/receipts` says who has seen it.
- Storing two numbers per member, not a row per message per person, keeps receipts cheap in
  groups of thousands.
- Read receipts can be off for an account (`showReadReceipts: false`): its reads still clear
  its unread count, but others don't see them. Like WhatsApp, someone who hides theirs doesn't
  see others' either.

### CH5. Unread counts, offline and sync
- Unread is the conversation's last `seq` minus the member's `readUpTo`, kept in the members
  table, so the conversation list needs no counting query. Mentions are counted separately.
- A client that reconnects calls `GET /chat/sync?since=<cursor>`, which returns the messages,
  edits, deletes, reactions and receipts after the cursor across the account's conversations,
  with a new cursor. Clients don't need to remember each conversation.
- History pages by `seq` (`?before=120&limit=50`), with keyset queries on
  `(conversation_id, seq)`.
- **Push when offline** goes through the notifications battery (ADR 0101), which sends it with
  Firebase Cloud Messaging (ADR 0063) to Android, iOS and browsers. Chat decides when a message
  deserves a notification; notifications owns preferences, quiet hours and delivery:
  - Each message to a member with no presence (ADR 0096) is a `chat.message` notification
    (`chat.mention` for mentions), sent after `marlin.chat.push-delay` (3s by default) unless
    it has been read by then, so reading it on another device doesn't buzz the phone.
  - The notification's key is the conversation, so ten messages show as one notification that
    updates. Reading the conversation anywhere withdraws it from the other devices, and the
    badge is the account's unread count.
  - Muting a conversation mutes its key. Quiet hours, and whether mentions break through a mute,
    are the account's notification settings.
  - The data carries the conversation id and `seq`, so a tap opens the conversation at that
    message.
  - A `ChatPushFormatter` provider in the app decides the text, such as "Ada: see you at 6", or
    only "New message" for privacy. Encrypted conversations (ADR 0100) always send no text.

### CH6. What a message can be
- Text up to `marlin.chat.max-length` (4,000 characters by default), with mentions (`@` an
  account id), and replies to an earlier message.
- **Reactions**: one row per account and emoji, sent to members as `message.reaction`.
- **Edits**: the text changes, with `editedAt`, up to `marlin.chat.edit-window` (15 minutes by
  default). Earlier versions are kept for moderation, not shown.
- **Deletes**: for me (hidden for one account), or for everyone (the text is removed, and a
  "message deleted" placeholder keeps the `seq`), by the sender within the edit window or by a
  group admin at any time.
- **Attachments**: uploaded to storage (ADR 0021) with a pre-signed URL, then sent as a message
  that refers to them. Files are checked for size and type, and served only to members.
- Pinned messages per conversation, and threads (replies under one message, with their own
  unread count) in phase 3.

### CH7. Typing and presence
- `chat.typing` is forwarded to the conversation's other members, at most once every 3 seconds
  per connection, and clients drop it after 5 seconds without another. It's never stored.
- `@Presence` (ADR 0096) on `ChatSocket` gives online, away and busy, and "last seen" is
  written to `chat_members` when an account's last connection leaves.

### CH8. Safety
- **Blocking:** a blocked account can't start a direct conversation or send in an existing
  one. Its messages in shared groups stay visible, as in most apps.
- **Reporting:** `POST /chat/messages/{id}/report` keeps the message and its edit history for
  moderators, who see reports in the admin screen (ADR 0098).
- **Rate limits:** messages per account per minute (`marlin.chat.rate`), beside the socket's
  own limits.
- **Filters:** `MessageFilter` providers in the app can reject or change a message before it's
  stored, for spam or banned words.
- **Retention:** `marlin.chat.retention` (such as `365d`) deletes older messages on a schedule.
  Deleting an account removes its messages' text and keeps placeholders, so others' histories
  stay in order.
- Messages can be encrypted at rest with `@Encrypt` (ADR 0025); search (CH9) then can't read
  them, and the config says so.

### CH9. Search and extending it
- `GET /chat/search?q=` uses Postgres full-text search, only over conversations the caller is
  in.
- Each step emits an app event (ADR 0089): `ChatMessageSent`, `ChatMessageRead`,
  `ChatMemberJoined` and the rest. An app adds features by listening, such as a bot that answers
  with an `@AiService` (ADR 0097), or an email for a long-unread mention.

## Not doing
- End-to-end encryption. It moves keys to devices and needs a protocol such as Signal's, which
  is a project of its own, and the server could no longer search, filter or moderate. ADR 0100
  plans it.
- Voice and video calls: that's WebRTC, a separate decision.
- Federation between apps, or protocols such as Matrix and XMPP.
- Guaranteed delivery over the socket itself. Messages are stored first, and sync fills any
  gap, so a lost socket message is only a delay.

## Phases
1. CH1 to CH5 and CH7: direct and group conversations, ordered and deduplicated messages, sent,
   delivered and read, unread counts, sync, history, typing and presence, and the TypeScript
   client.
2. CH6's replies, reactions, edits, deletes, mentions and attachments, and push and muting
   through ADR 0101.
3. CH8 and CH9: blocking, reports in the admin screen, filters, retention, search, pins and
   threads.

## Consequences
- An app gets a chat with the ticks, counts and offline behaviour users expect, in tables it
  owns and can query.
- Every message is a database write, and every delivered or read update is a small one. That
  fits most apps; one with millions of messages a minute needs partitioned tables, which a
  later phase can add.
- Delivered depends on the client reporting it. A client that doesn't call `chat.delivered`
  leaves messages at sent; the TypeScript client does it for the app.
- The battery waits on ADR 0069 phase 2 and ADR 0096 for the TypeScript socket client and
  presence, and on ADR 0101 phase 2 for push.

## As built (phase 1, 2026-12-30)
- marlin-chat holds `Chat` and its records; `marlin add chat` needs postgres, security and
  websockets, and writes the migration, `ChatModule`, `ChatSocket`, `ChatController` and
  `ChatControllerTest`. The library's tests render the socket and controller from the CLI's
  templates, so what apps get is what's tested.
- The migration has `chat_conversations`, `chat_members`, `chat_messages` and a
  `chat_accounts` table: an account's `show_read_receipts` and `last_seen_at` are kept once per
  account, not in every `chat_members` row. Phase 2's tables went into the same migration, since
  no app had applied it yet.
- Messages a client sends on the socket are `send`, `delivered`, `read`, `typing` and `join`,
  without the `chat.` prefix, since the socket is `/chat`. The server sends `message.sent`,
  `message.new`, `message.delivered`, `message.read`, `conversation.new`, `conversation.read`
  (to an account's other connections when it reads), `conversation.left` and `chat.typing`.
- CH2's roles: one owner, any number of admins and members. Admins add and remove members and
  rename; only the owner adds or removes admins. `{"role": "OWNER"}` hands a group over and
  makes the old owner an admin, so there's always one owner; an owner who leaves hands it to the
  earliest admin, or else the earliest member. Role changes are `ROLE` notes in the history. A
  direct conversation can't be left.
- A member sees messages from the note that added them (`visible_from`), and that note is their
  first unread message.
- CH5's sync cursor is built from Postgres transaction ids (`xid8`). Each row records the
  transaction that last wrote it, and a finished sync's cursor is the oldest transaction still
  running when it began (`pg_snapshot_xmin`), so a message that commits after a later one isn't
  skipped. A message can come twice across syncs, and clients keep one per id. While a sync
  pages (`marlin.chat.sync-page`, 500), its cursor carries the horizon it will end on.
- `message.delivered` and `message.read` go to senders only: for each sender of a message in the
  range a member's number moved over, how far every other member has now got.
- Each connection joins the presence rooms (`chat:<id>`) of its account's latest 500
  conversations on open, and the client sends `join` for a new one. A removed member's open
  connections stay in that room until they reconnect, since `Sockets` can't make another
  connection leave a room.
- The library's request records carry `@NotBlank`, `@NotNull` and `@Size`, so the generated
  validation and the TypeScript client's types follow them. `Sockets.users(subjects)` sends to
  many accounts in one broadcast, and `TestUser.subject()` gives a test user's id.
- `marlin ts-client` types `api.chat` and `api.sockets.chat` from the app's controller and
  socket. Phase 2 adds `api.chat.live()`, which sends `delivered` for the app.
- Not in phase 1: a tenant column, and the app events of CH9, which come with phase 3.

## As built (phase 2, messages, 2026-12-30)
- CH6 without push: `replyTo` and `mentions` on a send; reactions (`chat_reactions`, at most 20
  emoji per account per message), edits within `marlin.chat.edit-window`, deletes for everyone
  and for one account (`chat_hidden`), and files (`chat_attachments`), up to 10 per message.
- Earlier texts of edited and deleted messages go to `chat_message_versions`, which only
  moderators read. Deleting for everyone removes the message's files from storage.
- A reply carries a quote of the message as it is now (id, seq, sender, its first 200
  characters, deleted or not), joined when read, so editing or deleting the quoted message shows
  in every reply.
- Mentions are a `text[]` on the message, and a member's unread mentions are counted over their
  unread messages only, so no separate table is needed.
- A reaction, edit or delete moves the message's `changed_in`, so the next sync sends it again;
  messages hidden for one account come in the sync's `hidden` list.
- `marlin add chat` now also needs `marlin add storage`. Files upload through the app (up to
  100 MB, `marlin.chat.attachments.max-size` 25 MB by default) or straight to storage with a
  signed link (`POST .../attachments/links`), checked with `stat` when the message is sent.
  Images are served inline, other files as downloads, only to members who can see the message.
- Edits, deletes, reactions and files go over HTTP; the socket tells members with
  `message.edited`, `message.deleted`, `message.hidden` and `message.reaction`.
- `api.chat.live()` in the TypeScript client opens the chat socket, sends `delivered` for new
  and synced messages (one per conversation per tick), joins new conversations' rooms, and syncs
  on connecting and after each reconnect, keeping the cursor.
- Push and muting wait for ADR 0101.

## As built (phase 3, safety and search, 2026-12-30)
- CH8 and CH9 without the admin screen, plus pins, threads and tenants. The tables went into the
  same unreleased migration: `chat_blocks`, `chat_reports`, `chat_pins` and `chat_thread_reads`,
  and new columns on `chat_messages` (`thread_root`, `reply_count`, `last_reply_at`,
  `text_sealed` and a generated `search` tsvector).
- **Blocking** is per pair, both ways: neither can start a direct conversation or send in the
  one they have, and typing isn't passed on. The blocker hears "Unblock them to send: DELETE
  /chat/blocks/<account>"; the blocked account hears that the other doesn't take its messages.
  Groups they share aren't affected. Routes: `GET`, `POST /chat/blocks`,
  `DELETE /chat/blocks/{account}`.
- **Reports** are `POST /chat/conversations/{id}/messages/{messageId}/report`, one per reporter
  and message, keeping the text as it was then. `GET /chat/reports` and
  `PATCH /chat/reports/{reportId}` are `@Roles("admin")` in the written controller; a report
  view has the message as it is now and its earlier texts, and resolving can delete the message
  for everyone at any time. The admin screen (ADR 0098) comes later.
- **Rate**: `marlin.chat.rate` (60 a minute, 0 for none) counts the account's stored messages in
  the last minute, so it holds across instances; over it is a 429.
- **Filters** are `Chat.builder(...).filter(MessageFilter)`, not providers found by type, since
  wiring doesn't scan. A filter accepts, replaces the text, or rejects with a reason the sender
  gets as a 400; filters run on sends and edits, outside the transaction.
- **Retention**: `marlin.chat.retention` (such as `365d`; `Config` durations now take `d`)
  deletes older messages in batches of 1,000 every `marlin.chat.purge-every` (1h), on one
  instance at a time through a Postgres advisory lock. The same purge deletes files uploaded a
  day ago and never sent. `Chat` is a `Lifecycle`, so the schedule starts and stops with the app;
  `chat.purge()` runs it at once.
- **Forgetting an account**: `chat.forget(account)` clears the text, mentions and earlier
  versions of its messages, which stay as deleted placeholders, and removes its reactions,
  hidden messages, thread reads, blocks, settings and files. It leaves its groups, handing over
  any it owns, and its direct conversations.
- **Encryption at rest**: `marlin.chat.encrypt: true` writes message text and earlier versions
  to `bytea` columns with the keys of `marlin.encryption` (ADR 0025), not `@Encrypt`, since the
  library's SQL isn't generated. Search then answers 400 saying why.
- **Search**: `GET /chat/search?q=&conversationId=&limit=` uses `websearch_to_tsquery` with the
  `simple` configuration (no language stemming, so it works for any language), over messages
  the caller can see, newest first, at most 50.
- **Pins**: a group's owner and admins, or either member of a direct conversation, pin up to 10
  messages. A pin writes a `PINNED` note quoting the message and sends `message.pinned`;
  messages carry `pinned`, and `GET .../pins` lists them. Deleting a message unpins it.
- **Threads**: a send with `thread` (the first message's id) is a reply in that thread. History
  without `?thread=` leaves replies out, and with it gives one thread. The first message carries
  `replies` (count, last reply, the reader's unread replies), from its own read number per
  account and thread; `read` with `thread` moves only that number and sends `thread.read` to the
  account's other connections. Replying reads the thread, not the conversation around it.
- Because threads share the conversation's `seq`, CH5's unread count became a count of the
  conversation's messages after `readUpTo` that aren't thread replies, on the
  `(conversation_id, seq)` key, and the conversation's last message is its last one outside
  threads.
- **App events**: with `.events(appEvents)`, which the written `ChatModule` passes, each step
  emits a `ChatEvent` inside its transaction: `ConversationCreated`, `MemberJoined`,
  `MemberLeft`, `MessageSent`, `MessageEdited`, `MessageDeleted`, `MessageDelivered`,
  `MessageRead`, `Reacted`, `Pinned` and `Reported`. An `@OnEvent(when = AFTER_COMMIT)` listener
  sees only what committed.
- **Tenants**: `marlin.chat.tenant-claim` (such as `tenant`) names the caller's claim. Each
  conversation records its tenant, every query by account filters by it, and a direct pair has
  one conversation per tenant. Socket messages don't run in a request, so `Tenants` can't find
  the tenant there; the chat reads the claim from the socket's caller instead. Calls from the
  app's own code, outside a request, see every tenant.

## As built (push and muting, 2027-01-01)
- CH5's push is a `ChatPush` interface in marlin-chat, so chat doesn't depend on
  marlin-notifications. `Chat.builder(...).push(...)` takes one; after a message commits, chat
  calls `message(ChatPushMessage)` for each member with no presence (`Sockets.online`), with the
  conversation's kind and group title, whether the message names the member, and
  `marlin.chat.push-delay` (3s, 0s to 10m). Reading a conversation to the end calls
  `read(member, conversationId)`. A `ChatPush` that fails is logged and doesn't fail the send.
- `ChatPushFormatter` became app code: `marlin add notifications` in an app with chat, or
  `marlin add chat` in an app with notifications, writes `chat/ChatNotices` (the `ChatPush`) and
  two records, `ChatMessageNotice` (`chat.message`) and `ChatMention` (`chat.mention`), whose
  `content(locale, count)` says what shows, such as "Ada" with "3 new messages". It edits
  `ChatModule` to pass `new ChatNotices(notifications)` and import `NotificationsModule`; a
  `ChatModule` the app has changed is left alone, with a note. `marlin remove notifications`
  takes the wiring out again. `ChatNotices.name(account)` returns the account id until the app
  returns a display name.
- Keys: `chat:<id>` for messages and `chat:<id>:mentions` for group mentions. Muting a
  conversation is muting `chat:<id>` through `PUT /notifications/mutes`, so mentions still
  arrive unless their key is muted too; no chat table or route changed. A mention in a direct
  conversation is a `chat.message`.
- "Unless it has been read by then" is the delay plus ADR 0101's withdraw: reading to the end
  withdraws both keys, which skips a push still waiting and clears one that was sent. Reading
  part of the conversation withdraws nothing.
- The record carries the conversation id and `seq`, and the notification links to
  `/chat/<id>`. The badge is the account's unread notifications, as ADR 0101 sends it.
  Encrypted conversations (ADR 0100) aren't built, so every notification has the text.

## As built (reports in the admin screen, 2027-01-02)
- The admin screen of ADR 0098 shows entities' tables, so it gained sections: an `@Admin` class
  without `entity` implements `AdminSection` and gives its own rows and actions (ADR 0098's
  notes). Chat's is app code, `chat/ChatReportsAdmin`, which `marlin add admin` writes in an app
  with chat and `marlin add chat` in one with admin, listed in ChatModule's controllers, under
  `@Roles("admin")`. `marlin remove` of either takes it out again.
- "Chat reports" opens on open reports, oldest first; a report shows the message as reported, as
  it is now and its earlier texts. "Dismiss report" and "Delete message for everyone" both need a
  reason, kept as the resolution (`Dismissed: ...`, `Deleted for everyone: ...`). Delete is only
  offered while the message is there and not deleted.
- `Chat.reportPage(open, limit, after)` pages reports by a `(created_at, id)` cursor: open ones
  oldest first, resolved ones or every one newest first. `Chat.reportById(id)` reads one. The
  existing `reports(open, limit)` is unchanged, since marlin-chat shipped in 0.1.0.
- `marlin add` used to leave a file's recorded fingerprint alone when another capability edited
  it, so `marlin remove chat` kept a ChatModule that `marlin add admin` or `add notifications`
  had changed, as if the developer had. The record now follows the CLI's own edits.
