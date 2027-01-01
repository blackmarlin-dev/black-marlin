---
title: Notification digests, grouping and delivery tracking
sidebar_label: Digests and tracking
---

# Notification digests, grouping and delivery tracking

[Notifications](notifications.md) covers sending one notification to the inbox, push and email.
An app that sends many, such as chat, comments or order updates, also needs them to behave:

- ten messages in one conversation show as one notification that updates, not ten;
- a message read on the laptop disappears from the phone;
- comments can come in one daily email instead of one each;
- nobody gets more than three pushes a day from a feature they don't care about;
- each delivery says where it got: sent, delivered, read, held, skipped, bounced.

All of it is in marlin-notifications (ADR 0101, phase 2), on the tables `marlin add notifications`
writes.

## Quick start

In an app with chat, `marlin add notifications` writes `chat/ChatNotices`, which chat calls for
each member who isn't connected. Each message is keyed by its conversation and waits three
seconds before going out:

```java title="chat/ChatNotices.java"
public final class ChatNotices implements ChatPush {

    private final Notifications notifications;

    public ChatNotices(Notifications notifications) {
        this.notifications = notifications;
    }

    @Override
    public void message(ChatPushMessage push) {
        UUID id = push.conversationId();
        ChatMessage message = push.message();
        notifications.notify(push.member(),
            new ChatMessageNotice(id, message.seq(),
                name(message.sender()), push.title(), text(message)),
            Delivery.key("chat:" + id).withDelay(push.delay()));
    }

    @Override
    public void read(String member, UUID conversationId) {
        notifications.withdraw(member, "chat:" + conversationId);
    }

    // Mentions, name(...) and text(...) are left out here.
}
```

- The inbox has each message at once. Three unread messages in the conversation are one row,
  "Grace" with "3 new messages", and count once for the badge.
- Each push replaces the last on the phone, since they share the key.
- If the member reads the conversation within three seconds, `read` withdraws it, and no push or
  email is sent. If they read it later, the push is cleared from their devices.

## Grouping by key

A notification with a key replaces the account's unread notification with the same key. The new
one stands for both: it's the one row in the inbox, with `count` saying how many, and the
unread count counts it once. Reading it reads the ones it replaced.

The record says what a group looks like by overriding `content(locale, count)`:

```java title="chat/ChatMessageNotice.java"
@Notification(type = "chat.message",
              description = "New messages in your conversations",
              channels = Channel.PUSH)
public record ChatMessageNotice(UUID conversation, long seq,
        String sender, String title, String text)
    implements Notifiable {

    @Override
    public Content content(Locale locale) {
        return content(locale, 1);
    }

    @Override
    public Content content(Locale locale, int count) {
        String heading = title == null ? sender
            : sender + " in " + title;
        return Content.of(heading)
            .body(count == 1 ? text : count + " new messages")
            .link("/chat/" + conversation);
    }
}
```

Without the override, the newest notification's own content shows. A read notification isn't
replaced, so the next message starts a new group.

## Withdrawing and delaying

`notifications.withdraw(account, key)` takes back the account's notifications with that key, such
as a conversation read on another device:

- they're marked read in the inbox, and open apps get `notification.read` with the key;
- what's still waiting to send, for a delay, quiet hours or a digest, is skipped as `withdrawn`;
- if a push reached a device, a silent push clears it there. Its data has `withdraw` (the key)
  and `badge`, and iOS gets `content-available`.

Reading one notification does the same for it: a push opened on the phone clears it from the
tablet, with `notificationIds` in the silent push's data, and `all` after read-all.

`Delivery` says how one notification goes:

| `Delivery` | Means |
| --- | --- |
| `Delivery.key("chat:42")` | Groups, mutes and withdraws by the key |
| `Delivery.after(Duration.ofSeconds(3))` | Each channel waits, up to a day; the inbox has it at once |
| `.withKey(...)`, `.withDelay(...)` | The same, on a `Delivery` you have |
| `.withTtl(Duration.ofHours(2))` | Not sent once it has waited longer, such as a sale ending today |

A notification that waited past its time to live is recorded as `EXPIRED`.

## Badges

Every push carries the account's unread count: `badge` in its data, and `aps.badge` for iOS, which
sets the app icon's number without the app running. A group counts once, so the badge matches the
inbox.

## Frequency and digests

A type says how often accounts may get it; the first is the default:

```java
@Notification(type = "comment.new",
              description = "Comments on your posts",
              channels = {Channel.PUSH, Channel.EMAIL},
              frequency = {Frequency.INSTANT, Frequency.DAILY,
                           Frequency.WEEKLY})
```

Without `frequency`, a type offers `INSTANT` and `DAILY`. An `urgent` type is always `INSTANT`.

Each account chooses per type and channel, and when its digests go, in its time zone:

```http
PUT /notifications/preferences
{
  "channels": [{"type": "comment.new", "channel": "EMAIL",
                "frequency": "DAILY"}],
  "timeZone": "Africa/Lagos",
  "digestAt": "18:00",
  "digestDay": "FRIDAY"
}
```

| Frequency | Goes |
| --- | --- |
| `INSTANT` | As it's sent |
| `HOURLY` | At the top of each hour |
| `DAILY` | Each day at `digestAt` (08:00 by default) |
| `WEEKLY` | On `digestDay` (Monday by default) at `digestAt` |

A digest is one message per channel. It leaves out what the account has read, withdrawn or turned
off since, and isn't sent when nothing is left; one notification left goes as itself. By default
it says how many, then each title, grouped by type, with links in email:

```text
Subject: 2 new notifications

- Grace commented on Launch notes
  https://shelf.example/posts/launch-notes
- Linus commented on Launch notes
  https://shelf.example/posts/launch-notes
```

`.digests(...)` on the builder writes it instead, such as in the account's language:

```java
Notifications.builder(db).live(live).fromConfig(config)
    .digests(digest -> Content.of(
        digest.locale().getLanguage().equals("fr")
            ? digest.items().size() + " nouvelles notifications"
            : digest.items().size() + " new notifications"))
    .build();
```

Quiet hours and snoozes gather what they hold the same way: it goes in one digest when they end.

## Caps

An account can cap a channel: at most so many a day, whatever sends them.

```http
PUT /notifications/preferences
{"caps": [{"channel": "PUSH", "perDay": 3}]}
```

After three pushes, the rest of the day goes into the next day's digest, at `digestAt`. Urgent
types still go. A digest counts as one.

## Tracking each delivery

Every notification has a delivery per channel, the inbox included, in `notification_deliveries`:

| Status | Means |
| --- | --- |
| `QUEUED` | Waiting: for its delay, a digest, quiet hours or a snooze, with until when |
| `SENT` | The provider took it, with the provider's id |
| `DELIVERED` | The device, or the open app, said it arrived |
| `READ` | It was opened: in the inbox, or a push tapped |
| `FAILED` | The provider refused it; retried on the queue when that may work |
| `BOUNCED` | The address doesn't exist |
| `SKIPPED` | Not sent, with why: turned off, muted, withdrawn, replaced, read already, over the rate limit |
| `EXPIRED` | Its time to live passed first |

`CLICKED` is there for link tracking, which comes later. Channels report what they can:

| Channel | Delivered | Read |
| --- | --- | --- |
| Inbox | The client reports it got `notification.new` | Marked read, or opened |
| Push | The client reports the push arrived | The client reports a tap |
| Email | Not known: `SENT` means the server took it | Not known |

Clients report with `POST /notifications/{id}/events`, `{"receipt": "DELIVERED"}` or `"OPENED"`,
and `"channel": "IN_APP"` for the inbox (push is the default). `notifications.deliveries(id)`
lists each delivery with its times, and `notifications.status(id)` is the furthest any got, such
as `READ`.

## Limits, retries and bounces

- **Rate limit:** an account gets at most 100 notifications of one type on one channel an hour
  (`marlin.notifications.rate.per-hour`, 0 for none), so a bug can't send a thousand pushes.
  The rest stay in the inbox, skipped with why.
- **Retries:** on the queue, a failure that may pass is tried again with backoff, up to five
  times. When FCM answers 429 with `Retry-After`, the next try waits that long, up to an hour.
- **Bounces:** an email the receiving server says has no mailbox (`550 5.1.1`, "user unknown") is
  `BOUNCED`, and email to that account is skipped until `notifications.clearBounce(account,
  Channel.EMAIL)`, such as when the account changes its address. A channel of your own throws
  `NotificationChannel.Bounced` for the same.

## Testing

In `record-only` mode, nothing is scheduled: what waits for a delay, quiet hours or a digest stays
`QUEUED` until `notifications.sendDue()` runs at a later clock. A test builds `Notifications` on
the app's `Db` with a clock of its own, one for when it's sent and one for the digest:

```java title="CommentsDigestTest.java"
@MarlinTest(AppModule.class)
class CommentsDigestTest {

    static Notifications at(Db db, String time) {
        return Notifications.builder(db).recordOnly(true)
            .clock(Clock.fixed(Instant.parse(time), ZoneOffset.UTC))
            .build();
    }

    @Test
    void commentsComeInOneEmailAtSix(Db db) {
        Notifications morning = at(db, "2027-01-04T10:00:00Z");
        morning.update("ada", new PreferenceChanges(List.of(
            new ChannelChange("comment.new", Channel.EMAIL, null,
                Frequency.DAILY)), null, "UTC", null,
            LocalTime.of(18, 0), null));
        morning.notify("ada", new NewComment("Launch notes", "Grace"));
        morning.notify("ada", new NewComment("Launch notes", "Linus"));

        Notifications evening = at(db, "2027-01-04T18:00:00Z");
        evening.sendDue();
        Sent digest = evening.recorded().digests().getFirst();
        assertEquals("2 new notifications", digest.content().title());
    }
}
```

`recorded().digests()` lists the digests, `recorded().withdrawn()` what was cleared from devices,
and each recorded push has its `count` and `unread`.

## Compared with Novu and Knock

| | Novu, Knock | Black Marlin |
| --- | --- | --- |
| Digests | A digest step in a workflow | A frequency per type and channel, chosen by the account |
| Grouping | By a digest key | By the notification's key, in the inbox and on devices |
| Withdrawing | Cancel a workflow run | `withdraw(account, key)`, with a silent push |
| Caps and quiet hours | Per workflow or subscriber | Per account and channel, urgent types exempt |
| Tracking | Their dashboard | `notification_deliveries`, in your database |

## When it fails

**A type that offers no frequency** fails the build:

```text
error: @Notification on Comment offers no frequency. Give one or more, the
  default first, such as frequency = Frequency.INSTANT.
```

**An urgent type with a digest:**

```text
error: @Notification on Alert is urgent, so it goes out at once, but its
  frequency offers DAILY. Give frequency = Frequency.INSTANT, or remove
  urgent = true.
```

**A frequency the type doesn't offer** answers 400: `order.shipped can be sent INSTANT or DAILY,
not HOURLY.`

**A cap on the inbox** answers 400: `The inbox has no cap: it keeps every notification. Cap PUSH
or EMAIL.`

**Over the rate limit,** the delivery is skipped with `over the rate limit of 100 an hour for
order.shipped on PUSH (marlin.notifications.rate.per-hour)`.

**After a bounce,** each email is skipped with when and why it bounced, ending `Fix it, then call
notifications.clearBounce(account, Channel.EMAIL).`

## Not here yet

- Escalating to email when a notification is still unread after a time, and open and click
  tracking (ADR 0101, phase 4).
- Digest defaults for a whole organisation.
- Without marlin-queue, what waits is scheduled in memory: after a restart it goes at the next
  `sendDue()` or digest for that account and channel.

## Related pages

- [Notifications](notifications.md): types, sending, the inbox and settings
- [Push messages](push-messages.md): device tokens and Firebase Cloud Messaging
- [Background jobs and queues](queues.md): the retries behind each channel
- [Chat](chat.md#push-notifications-when-away): what chat sends, and muting a conversation
