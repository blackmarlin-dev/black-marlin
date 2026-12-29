# 0099. A chat battery: conversations, history, delivered and read

**Status:** Proposed, after launch · **Date:** 2026-12-30 · **Builds on:** [0021](0021-files-streamed-bodies-uploads-and-storage.md), [0060](0060-batteries.md), [0063](0063-firebase.md), [0069](0069-websockets.md), [0089](0089-in-process-events.md), [0096](0096-socket-presence.md), [0098](0098-admin-screen.md), [0101](0101-notifications-battery.md)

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
