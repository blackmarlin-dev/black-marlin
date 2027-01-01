---
title: Notifications (in-app inbox, push and email)
---

# Notifications

`marlin add notifications` gives an app one call for every notification it sends:

```java
notifications.notify(customerId, new OrderShipped("1042", "DHL"));
```

- every notification is kept in the account's inbox, with an unread count for a badge, live in
  open apps over [server-sent events](server-sent-events.md);
- it's also sent by [push](push-messages.md) and [email](mail.md), on the channels its type lists;
- each account decides: channels on or off per type, how often, quiet hours, a snooze, caps, and
  mutes;
- nothing is sent for a transaction that rolls back, and a slow provider never holds up a request;
- each channel's delivery is recorded: sent, delivered, read, held, skipped and why, failed.

The tables and the controller are written into your app. The rules, such as who gets what and
when, are in the marlin-notifications library (ADR 0101).

## Quick start

```bash
marlin add postgres security   # any it lacks
marlin add queue mail          # optional: email, retried on the queue
marlin add notifications
```

```text
Updated build.gradle.kts
Updated src/main/resources/application.yml
Updated src/main/resources/application-test.yml
Created src/main/resources/db/migration/V3__marlin_notifications.sql
Created src/main/java/com/example/shelf/notifications/controller/NotificationsController.java
Created src/test/java/com/example/shelf/notifications/controller/NotificationsControllerTest.java
Created src/main/java/com/example/shelf/notifications/Announcement.java
Created src/main/java/com/example/shelf/notifications/NotificationsModule.java
Updated src/main/java/com/example/shelf/AppModule.java
```

`NotificationsModule` builds `Notifications` with the channels the app has. With marlin-mail and
marlin-queue, as above:

```java title="notifications/NotificationsModule.java"
@Provides
static Notifications notifications(Db db, EventChannels live,
                                   Config config, Mailer mailer,
                                   Queues queues) {
    return Notifications.builder(db).live(live).fromConfig(config)
        .mailer(mailer)
        // Where each account's email goes, such as the address
        // saved from its token; empty skips it.
        .emails(account -> Optional.empty())
        .queues(queues)
        .build();
}
```

With [marlin-accounts](../security/accounts.md), `emails(...)` reads the address each account signs
in with. With [Firebase push](push-messages.md), the module adds `.push(push)`. Add a channel
later by adding its line here.

## Notification types

A notification is a record with `@Notification`. Its type is the name accounts see in their
settings, and its `content` is what it says:

```java title="orders/OrderShipped.java"
@Notification(type = "order.shipped",
              description = "When an order leaves the warehouse",
              channels = {Channel.PUSH, Channel.EMAIL})
public record OrderShipped(String orderNumber, String carrier)
    implements Notifiable {

    @Override
    public Content content(Locale locale) {
        return Content.of("Your order " + orderNumber + " is on its way")
            .body("Sent with " + carrier + ".")
            .link("/orders/" + orderNumber);
    }
}
```

| `@Notification` | Means |
| --- | --- |
| `type` | The name in the settings screen: lowercase words joined by `.`, `-` or `_` |
| `description` | What it's about, shown next to the type |
| `channels` | Where it goes besides the inbox: `PUSH`, `EMAIL` |
| `required` | Accounts can't turn it off, or mute it |
| `urgent` | Sent during quiet hours and snoozes too |
| `emailTemplate` | A [template](templates.md) for the email's HTML, such as `notifications/order-shipped` |

The build checks each type: it's a record, it implements `Notifiable`, its type is well formed, and
no two records share one. The processor lists every type in `marlin-metadata.json`, so the settings
screen and the [TypeScript client](#in-the-typescript-client) know them all.

`content` gets the account's language, `marlin.notifications.locale` by default, or what
`.locale(account -> ...)` on the builder says.

## Sending

Inject `Notifications` and call `notify` with the account and the record:

```java title="orders/OrdersService.java"
public class OrdersService {

    private final OrdersRepository orders;
    private final Notifications notifications;

    public OrdersService(OrdersRepository orders,
                         Notifications notifications) {
        this.orders = orders;
        this.notifications = notifications;
    }

    @Transactional
    public Order ship(UUID id, String carrier) {
        Order order = orders.findById(id).orElseThrow().shipped(carrier);
        orders.update(order);
        notifications.notify(order.customerId(),
            new OrderShipped(order.number(), carrier));
        return order;
    }
}
```

`notify` stores the notification in the caller's transaction and returns its id. Each channel is
sent after the commit: on the queue with marlin-queue, retried with backoff; otherwise on a virtual
thread, once. If `update` fails and the transaction rolls back, nothing is kept or sent.

Give a notification a key when it's about one thing, such as a conversation or an order. Muting
the key mutes it, a newer unread notification with the key replaces it in the inbox and on phones,
and `withdraw(account, key)` takes it back:

```java
notifications.notify(memberId, new NewComment(post.title(), author),
    Delivery.key("post:" + post.id()));
```

[Digests, grouping and delivery tracking](notification-digests.md) covers keys, delays, digests,
caps and each delivery's status.

## The inbox

Every notification is in the account's inbox, whatever channels it also went to.
`NotificationsController` serves it to the signed-in caller:

| Route | Does |
| --- | --- |
| `GET /notifications` | The inbox, newest first, with `unread`; `?before=<next>` for the next page |
| `GET /notifications/unread` | `{"unread": 3}`, for a badge |
| `GET /notifications/live` | Server-sent events: `notification.new`, `notification.read` |
| `POST /notifications/{id}/read` | Marks one read |
| `POST /notifications/read-all` | Marks all read |
| `POST /notifications/{id}/events` | A push, or the live inbox, was `DELIVERED` or `OPENED` |

Each item has the content, the key, when it was sent and read, and `data`, the record's fields:

```json
{
  "id": "01943b2e-7c1a-7d4e-9f3a-5b2c8e1d4a6f",
  "type": "order.shipped",
  "title": "Your order 1042 is on its way",
  "body": "Sent with DHL.",
  "link": "/orders/1042",
  "data": {"orderNumber": "1042", "carrier": "DHL"},
  "count": 1,
  "createdAt": "2027-01-01T09:30:00Z",
  "readAt": null
}
```

`/notifications/live` sends `notification.unread` when it opens, then `notification.new` with the
item, the id it `replaces` and the unread count, and `notification.read` with the `id`, or the
`key` withdrawn, the `ids` read and the count. It
reaches every open app of the account, on any instance, as [server-sent
events](server-sent-events.md) do.

An account only sees its own notifications: another account's id answers 404.

## Settings

`GET /notifications/preferences` gives the settings screen everything it shows: every type the app
has, its channels with whether each is on and how often, then the quiet hours, time zone, snooze,
mutes, caps and digest time.

```json
{
  "types": [{
    "type": "order.shipped",
    "description": "When an order leaves the warehouse",
    "required": false, "urgent": false,
    "frequencies": ["INSTANT", "DAILY"],
    "channels": [
      {"channel": "PUSH", "on": true, "frequency": "INSTANT"},
      {"channel": "EMAIL", "on": true, "frequency": "DAILY"}]
  }],
  "quietHours": [{"channel": "PUSH", "from": "22:00", "to": "07:00"}],
  "timeZone": "Africa/Lagos",
  "snoozedUntil": null,
  "mutes": [{"key": "post:launch-notes", "until": null}],
  "caps": [{"channel": "PUSH", "perDay": 3}],
  "digestAt": "08:00",
  "digestDay": "MONDAY"
}
```

| Route | Body | Does |
| --- | --- | --- |
| `PUT /notifications/preferences` | `channels`, `quietHours`, `timeZone`, `caps`, `digestAt`, `digestDay`, each optional | Turns channels on or off, or sets how often, per type; replaces the quiet hours and caps |
| `PUT /notifications/snooze` | `{"until": "..."}` | Holds everything but urgent types, for up to 30 days |
| `DELETE /notifications/snooze` | | Ends the snooze |
| `PUT /notifications/mutes` | `{"key": "...", "until": null}` | Mutes a key, until a time or for good |
| `DELETE /notifications/mutes/{key}` | | Unmutes it |

When each channel is sent, the account's settings decide:

- a channel turned off for the type is skipped, unless the type is `required`;
- a muted key is skipped everywhere but the inbox, unless the type is `required`;
- quiet hours, a snooze, a cap or a chosen frequency gather it into a digest, unless the type is
  `urgent`;
- a notification read or withdrawn in the meantime isn't sent.

What's held or skipped stays in the inbox.

## Push and email

**Push** goes to each device the account registered with Firebase (`POST /me/push-tokens`, see
[Push messages](push-messages.md)). Its data has `notificationId`, `type`, `link`, `key` and
`badge`, the unread count, so the app opens the right screen, and reports back:

```http
POST /notifications/01943b2e-.../events
{"receipt": "OPENED"}
```

`DELIVERED` records that it reached the device. `OPENED` also marks the notification read, in the
inbox and on the account's other open apps.

**Email** uses the title as the subject, and the body and link as the text. With `emailTemplate`,
the template renders the HTML from `notification` (the record), `content` and `account`.

Every delivery is recorded in `notification_deliveries`: `notifications.deliveries(id)` lists them,
and [Digests, grouping and delivery tracking](notification-digests.md#tracking-each-delivery)
describes each status.

## In the TypeScript client

`marlin ts-client` types the routes like any others: `api.notifications.inbox()`,
`api.notifications.preferences()`, `api.notifications.report(...)`. Each inbox item is typed by
its type, so checking `type` narrows `data` to that record's fields:

```ts
const inbox = await api.notifications.inbox({});
for (const item of inbox.items) {
  if (item.type === "order.shipped") {
    show(item.title, item.data.orderNumber);
  }
}

api.notifications.live({}, {
  onEvent(event) {
    const { unread } = event.data as { unread: number };
    setBadge(unread);
  },
});
```

## Configuration

| Key | Default | Means |
| --- | --- | --- |
| `marlin.notifications.locale` | `en` | The language `content(locale)` gets |
| `marlin.notifications.queue` | `notifications` | The queue each channel and digest is sent on |
| `marlin.notifications.rate.per-hour` | `100` | The most of one type an account gets on a channel in an hour; 0 for no limit |
| `marlin.notifications.record-only` | `false` | Record instead of sending; the dev and test profiles only |

## Testing

`marlin add notifications` sets `record-only: true` in `application-test.yml`. Notifications are
kept in the inbox as usual, and each channel is recorded instead of sent, right after the
transaction commits, so a test can look at once:

```java title="OrdersServiceTest.java"
@MarlinTest(AppModule.class)
class OrdersServiceTest {

    @Test
    void shippingTellsTheCustomer(OrdersService orders,
                                  Notifications notifications) {
        Order order = orders.ship(ORDER_ID, "DHL");

        var sent = notifications.recorded().sent(OrderShipped.class);
        assertEquals(List.of(Channel.IN_APP, Channel.PUSH, Channel.EMAIL),
            sent.stream().map(Sent::channel).toList());
        assertEquals("Your order " + order.number() + " is on its way",
            sent.get(1).content().title());
    }
}
```

`recorded().sentTo(account)` filters by account, and `notSent()` says which channels didn't send
and why, such as `turned off for order.shipped` or `held: quiet hours until 07:00`.

## Coming from Laravel, Novu or Knock

| | Laravel | Novu, Knock | Black Marlin |
| --- | --- | --- | --- |
| A notification | A class with `via()` and `toMail()` | A workflow in their dashboard | A record with `@Notification` and `content()` |
| Sending | `$user->notify(...)` | An API call to their service | `notifications.notify(account, record)` |
| After a rollback | Sent, unless queued `afterCommit` | Sent | Never sent |
| The inbox | The `notifications` table | Their hosted feed | The `notifications` table, live over SSE |
| Preferences | Yours to build | Per workflow and channel | Per type and channel: on or off, how often; quiet hours, snooze, caps, mutes |
| Tests | `Notification::fake()` | A test environment | `record-only` and `recorded()` |

## When it fails

**A record that isn't a type.** `notify` with a record the processor didn't register:

```text
java.lang.IllegalArgumentException: com.example.shelf.Stray isn't a
  notification type. Annotate it with @Notification(type = "...") and
  build with marlin-processor, which registers it.
```

**Two records with one type** fail the build:

```text
OrderDispatched.java:11: error: Two notification records have type
  order.shipped: com.example.shelf.orders.OrderShipped and
  com.example.shelf.orders.OrderDispatched. Accounts choose their settings
  by type, so give one of them another @Notification(type = ...).
```

**A record without `content`:**

```text
OrderShipped.java:8: error: @Notification record OrderShipped doesn't say
  what it shows. Add implements Notifiable, with public Content
  content(Locale locale) { return Content.of("..."); }.
```

**A channel the app hasn't set up.** A type lists `PUSH` but the builder has no `.push(...)`. The
app says so at startup, and each push is skipped with the same reason:

```text
WARN  marlin.notifications  Notification type order.shipped goes to PUSH,
  which isn't set up, so it's skipped there. Run `marlin add firebase`,
  then build Notifications with .push(push).
```

**Recording outside tests.** `record-only` in `application.yml` would send nothing, so the app
won't start:

```text
ERROR  marlin  Couldn't start: marlin.notifications.record-only is on
  outside the dev and test profiles, so no notification would reach
  anyone. Set it in application-test.yml only.
```

**A setting the type doesn't allow** answers 400 with what to change, such as `security.sign-in
can't be turned off: the app needs every account to get it.`

## Not here yet

ADR 0101 builds this in phases. Coming next: SMS, WhatsApp, Telegram, web push, Slack and the
other channels, with verified contacts; escalation; a Dev UI section; and a notifications service
that several services send to.

## Related pages

- [Digests, grouping and delivery tracking](notification-digests.md): keys, withdrawing, digests,
  caps and statuses
- [Push messages](push-messages.md): device tokens and Firebase Cloud Messaging
- [Mail](mail.md): SMTP, templates and the mail queue
- [Queues](queues.md): retries and backoff for each channel
- [Server-sent events](server-sent-events.md): how the live inbox reaches every instance
- [Chat](chat.md#push-notifications-when-away): new messages for members who aren't connected
