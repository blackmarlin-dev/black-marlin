---
title: Chat moderation (block, report, filter, retention)
---

# Chat moderation

The [chat](chat.md) `marlin add chat` writes comes with what an app needs to keep it safe and
within the law:

- blocking, so one account stops another's direct messages;
- reports, which keep the message as it was for the app's moderators;
- a rate limit, and filters that refuse or change messages before they're stored;
- retention, which deletes old messages, and forgetting an account when it's deleted;
- message text encrypted in the database, and tenants kept apart;
- an app event for each step, to add your own rules.

## Quick start

Most of it is on already. Turn on retention, and point the moderators' routes at your own role,
in `application.yml` and `ChatController`:

```yaml
marlin:
  chat:
    rate: 60            # messages an account sends a minute
    retention: 365d     # delete messages after a year
```

```java
@Get("/reports")
@Roles("moderator")
public List<ReportView> reports(@Query Boolean open,
                                @Query Integer limit) {
    return chat.reports(open, limit);
}
```

The written controller allows `admin` on `GET /chat/reports` and `PATCH /chat/reports/{id}`.

## Blocking

`POST /chat/blocks` with `{"account": "..."}` blocks an account; `GET /chat/blocks` lists them,
and `DELETE /chat/blocks/{account}` unblocks.

A block works both ways. Neither account can start a direct conversation with the other, or send
in the one they have, and typing isn't passed on. Groups they share aren't affected, as in most
chat apps: their messages there stay visible to everyone.

## Reports

`POST /chat/conversations/{id}/messages/{messageId}/report`, with an optional
`{"reason": "harassment"}`, reports a message. The report keeps the message's text as it was
then, so editing or deleting it afterwards hides nothing. Reporting the same message again
returns the first report.

Moderators read the open reports, oldest first, with each message as it is now and its earlier
texts:

```bash
curl -H "Authorization: Bearer $TOKEN" localhost:6275/chat/reports
```

and close one with what they did. `deleteMessage` deletes it for everyone, at any time:

```bash
curl -X PATCH -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"resolution": "removed, sender warned", "deleteMessage": true}' \
  localhost:6275/chat/reports/0195a0c4-2b1e-7c3f-9d2a-6f1e8b0c7d41
```

`?open=false` lists closed reports too.

### In the admin screen

With [marlin-admin](./admin-panel.md), moderators work through reports at `/admin` instead of
calling the routes. `marlin add admin` in an app with chat, or `marlin add chat` in one with
admin, writes `chat/ChatReportsAdmin` and lists it in ChatModule's controllers:

```text
Created src/main/java/com/example/shelf/chat/ChatReportsAdmin.java
```

"Chat reports" opens on the open reports, oldest first, with who reported what and why. A
report shows the message as it was reported, as it is now and its earlier texts. Moderators
dismiss it or delete the message for everyone, and say why; the reason is kept as the report's
resolution, such as `Deleted for everyone: spam`. Staff with the `admin` role see it; change
`@Roles` on `ChatReportsAdmin` for a moderator role of your own.

`ChatReportsAdmin` is your code: show display names instead of account ids, or link the
sender to their account. For your own pages, `chat.reportPage(open, limit, after)` pages
through reports with a cursor, and `chat.reportById(id)` reads one.

## Rate limits and filters

`marlin.chat.rate` (60 by default) is the most messages an account sends a minute. It counts
the stored messages, so it holds however many instances run. `0` turns it off.

A filter checks each message before it's stored or edited. Add filters in `ChatModule`:

```java
@Module(imports = {DatabaseModule.class, StorageModule.class},
    controllers = {ChatSocket.class, ChatController.class},
    exports = Chat.class)
public final class ChatModule {

    @Provides
    static Chat chat(Db db, Sockets sockets, Storage storage,
                     AppEvents events, Config config) {
        return Chat.builder(db, sockets).storage(storage)
            .events(events).fromConfig(config)
            .filter(ChatModule::noInviteLinks)
            .build();
    }

    static MessageFilter.Verdict noInviteLinks(
            MessageFilter.Draft draft) {
        if (draft.text().contains("discord.gg/")) {
            return MessageFilter.reject("Invite links aren't allowed"
                + " here. Remove the link and send again.");
        }
        return MessageFilter.accept();
    }
}
```

- `accept()` keeps the text, `replace(text)` stores other text, such as with a word masked, and
  `reject(reason)` refuses the message: the sender gets a 400 with the reason, so say what to
  change.
- The draft has the account, the conversation, the text and the mentions.
- Filters run in the order added, each on what the one before left, outside the database
  transaction, so one can call a moderation service.

## Keeping and forgetting

With `marlin.chat.retention` set, such as `365d`, messages older than it are deleted with their
files every `marlin.chat.purge-every` (an hour). One instance purges at a time, in batches. The
same purge deletes files uploaded a day ago and never sent. `chat.purge()` runs it at once.

Clients keep what they have: a sync doesn't tell them a message went. Drop old messages on the
device with the same rule if they shouldn't stay there.

When the app deletes an account, call `chat.forget`:

```java
public class Accounts {

    private final Chat chat;

    public Accounts(Chat chat) {
        this.chat = chat;
    }

    public void delete(String account) {
        // ... delete the account's own rows
        chat.forget(account);
    }
}
```

It clears the text, mentions and earlier versions of the account's messages, which stay as
deleted placeholders so the others' conversations keep their order. It removes the account's
reactions, blocks, settings and files, leaves its groups (handing over any it owns) and its
direct conversations.

## Encryption at rest

```yaml
marlin:
  chat:
    encrypt: true
```

Message text and its earlier versions are then encrypted in the database with the keys of
[`marlin.encryption`](../data/encrypted-columns.md), the same as `@Encrypt` columns, and
decrypted as they're read. A database dump or backup holds no readable messages.

Search is off then, since the database can't read the text: `GET /chat/search` answers 400. The
server still reads messages to filter and moderate them; that's what end-to-end encryption,
planned separately, would change.

## Tenants

```yaml
marlin:
  chat:
    tenant-claim: tenant
```

Each conversation then belongs to the tenant in the caller's `tenant` claim, and each tenant
sees only its own: conversations, sync, search and reports. The same two accounts have a
separate direct conversation in each tenant. A caller without the claim gets a 403.

The chat reads the claim itself, on HTTP and on the socket, since socket messages don't run in a
request where [`Tenants`](../data/entities.md#multi-tenancy) could find it. Calls from the app's
own code outside a request, such as a job, see every tenant.

## App events

`ChatModule` passes the app's [events](events.md) to the chat, and each step is a `ChatEvent`:
`ConversationCreated`, `MemberJoined`, `MemberLeft`, `MessageSent`, `MessageEdited`,
`MessageDeleted`, `MessageDelivered`, `MessageRead`, `Reacted`, `Pinned` and `Reported`.

```java
public class Moderators {

    private final Mailer mailer;

    public Moderators(Mailer mailer) {
        this.mailer = mailer;
    }

    @OnEvent(when = OnEvent.When.AFTER_COMMIT)
    public void reported(ChatEvent.Reported event) {
        mailer.queue(Email.to("moderators@shelf.app")
            .subject("A chat message was reported")
            .text(event.report().text()));
    }
}
```

Events are emitted inside the chat's transaction. An `AFTER_COMMIT` listener sees only what was
stored; a `NOW` listener that throws rolls the step back, so it can refuse one.

## Testing

Block in one test user's name, then send as the other:

```java
@Test
void aBlockedAccountCantSend(TestClient client) {
    var id = client.as(ADA).post("/chat/conversations/direct",
        Map.of("with", BOB.subject())).json(Conversation.class).id();
    client.as(ADA).post("/chat/blocks",
        Map.of("account", BOB.subject()));

    var sent = client.as(BOB).post(
        "/chat/conversations/" + id + "/messages",
        Map.of("clientId", "b-1", "text", "hello?"));
    assertEquals(403, sent.status());
}
```

`app.get(AppEvents.class).record()` collects the events a test causes, and `chat.purge()` runs
retention without waiting for the schedule.

## Compared with other chat services

| | Stream, Sendbird | Your own socket.io | Marlin |
| --- | --- | --- | --- |
| Blocking | Built in | Yours to write | Built in, both ways |
| Reports | Their dashboard | Yours to write | Routes and an admin screen, with the text kept |
| Filters | Their word lists | Yours to write | `MessageFilter` in your code |
| Retention | Their setting | Yours to write | `marlin.chat.retention` |
| Encryption at rest | Theirs | Yours to write | `marlin.chat.encrypt` |

## When it fails

**A blocked account that sends** gets a 403:

```text
ada-5c1f doesn't take messages from you.
```

**Sending to someone you blocked** says how to undo it:

```text
You've blocked bob-9e2a. Unblock them to send: DELETE /chat/blocks/bob-9e2a.
```

**Over the rate** is a 429 that names the setting:

```text
You've sent 20 messages in the last minute, the most marlin.chat.rate
  allows. Wait a moment, then send again.
```

**A filter's refusal** is a 400 with the filter's reason, such as:

```text
Links to spam-link.example aren't allowed here. Remove the link and send
  again.
```

**Resolving a closed report** is a 409 that says who closed it and how.

**A caller without the tenant claim** gets a 403:

```text
Your sign-in has no 'tenant' claim, and the chat keeps each tenant's
  conversations apart (marlin.chat.tenant-claim). Sign in with a token
  that names the tenant.
```

**Searching encrypted messages** is a 400:

```text
Search is off: messages are kept encrypted (marlin.chat.encrypt), so the
  database can't read them. Search the messages on the device instead.
```

## Related pages

- [Chat](chat.md): conversations, messages, receipts and sync
- [Events](events.md): listening for `ChatEvent`
- [Encrypted columns](../data/encrypted-columns.md): the keys encrypted messages use
- [A multi-tenant SaaS API](../recipes/multi-tenant-saas-api.md): tenants in the rest of the app
