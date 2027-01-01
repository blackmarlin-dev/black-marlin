# 0101. Notifications: one `notify`, every channel, the user's own settings

**Status:** In progress: phase 2 of 5 built · **Date:** 2026-12-30 · **Builds on:** [0020](0020-queue-with-postgres-redis-and-memory-stores.md), [0022](0022-templates-jte-and-handlebars-behind-view.md), [0023](0023-mail-rendered-now-sent-by-smtp-or-the-queue.md), [0059](0059-devices-and-risk.md), [0060](0060-batteries.md), [0063](0063-firebase.md), [0064](0064-server-sent-events.md), [0089](0089-in-process-events.md), [0072](0072-mfa-and-one-time-codes-as-features.md), [0033](0033-typescript-client.md)

## Context
ADR 0060 lists notifications as a battery in one paragraph: `notify(account, notification)`
sends to each channel the account has turned on. The chat battery (ADR 0099) then grew its own
rules for push: wait a few seconds, skip what's already read, one notification per conversation,
mute and quiet hours, clear it when read elsewhere. Those aren't chat rules. "Your order
shipped", "a payment failed", "Ada mentioned you" and "your export is ready" need the same, and
users expect one place to choose what reaches them and how.

Without a shared layer, each feature calls mail, SMS and Firebase (ADR 0063) itself, and
settings, quiet hours and unsubscribe links differ from one feature to the next. Laravel's
notifications are the model many teams know: a notification class, channels, and the user's
preferences deciding which channels run. Novu and Knock sell the same as a service, with an
inbox and preferences on top.

## Decision

### N1. A notification is a record with a type
```java
@Notification(type = "order.shipped", channels = {IN_APP, PUSH, EMAIL})
public record OrderShipped(String orderNumber, String carrier, URI tracking)
    implements Notifiable {

    @Override
    public Content content(Locale locale) {
        return Content.of("Your order " + orderNumber + " is on its way")
            .body("Sent with " + carrier + ".")
            .link(tracking);
    }
}
```
```java
notifications.notify(account.id(), new OrderShipped(order.number(), "DHL", tracking));
```
- `marlin add notifications` adds `marlin-notifications` and writes the tables (`notifications`,
  `notification_preferences`, `notification_deliveries`), `NotificationsController` for the inbox
  and preferences, and their tests.
- The type is the name users and preferences see. The processor collects every `@Notification`
  into a list for the preferences screen and `marlin-metadata.json`, and fails the build for two
  records with one type.
- `notify` stores the notification in the caller's transaction and returns. Delivery runs on the
  queue (ADR 0020) after commit, so a rolled-back order sends nothing, and a slow provider never
  holds up a request.
- Templates (ADR 0022) can replace `content(...)` for email, by type:
  `templates/notifications/order.shipped.jte`.

### N2. Channels
Each channel is an adapter that speaks the provider's HTTP API through marlin-client: no vendor
SDKs, the same as Firebase (ADR 0063). `marlin add notifications --channels whatsapp,sms:termii`
adds the adapters, their config keys and `.env.example` entries. Keys come from secrets.

| Channel | Providers | Notes |
| --- | --- | --- |
| In-app | The `notifications` table, live over server-sent events (ADR 0064) or sockets | Always kept, so the inbox is the history |
| Mobile push | Firebase Cloud Messaging (ADR 0063); APNs directly for iOS apps without Firebase | To each device with a token (ADR 0059) |
| Web push | The Web Push standard with VAPID keys, no Firebase needed | Chrome, Firefox, Edge and Safari, with the browser's permission |
| Email | marlin-mail (ADR 0023): SMTP, or the HTTP APIs of SES, SendGrid, Postmark, Mailgun and Resend | One-click unsubscribe and `List-Unsubscribe` headers |
| SMS | Twilio, Vonage, AWS SNS, Termii, Africa's Talking | Off unless a type lists it, since it costs money; `STOP` replies opt the number out |
| WhatsApp | The WhatsApp Business Cloud API (Meta), or Twilio's WhatsApp | Needs the account's opt-in, and Meta's approved templates outside the 24-hour window |
| Telegram | The Bot API | The account links its chat by opening `t.me/<bot>?start=<code>` |
| Slack, Microsoft Teams, Discord | Incoming webhooks, or Slack's `chat.postMessage` | Mostly for staff and teams: a channel per type, such as failed payments to `#billing` |
| Webhook | ADR 0060's signed outgoing webhooks | For customers' own systems |
| Your own | A `NotificationChannel` provider, one method | Viber, LINE, RCS, voice calls, an internal tool |

**Contacts and consent.** Push tokens come from devices, but other channels need an address the
account has proved and agreed to:
- `notification_contacts` holds each account's addresses per channel: email, phone, WhatsApp
  number, Telegram chat, Slack user. Each has `verifiedAt`, and for WhatsApp and SMS
  `consentAt` with how consent was given, since Meta and carriers require it.
- Phones are verified with a one-time code (ADR 0072) and reused for SMS and WhatsApp. Telegram
  links through the bot's start code, and Slack through sign-in with Slack.
- A channel without a verified contact is skipped, and recorded as skipped and why (N6).

**What each channel shows.** `Content` has a title, body, link and image. Each adapter renders
it as well as its channel allows: plain text for SMS, within 160 characters where it can;
Markdown for Telegram and Slack; Adaptive Cards for Teams. A type can give a channel its own
content:
```java
.whatsapp(WhatsApp.template("order_shipped", "en", orderNumber, carrier))
.sms("Order " + orderNumber + " shipped: " + tracking)
```
WhatsApp templates are approved by Meta, not by the build, so at startup Marlin reads the
account's template list and warns about a name or parameter count that doesn't match.

**Fallbacks.** A type can try channels in order instead of all at once, which matters where
WhatsApp is cheaper and more read than SMS:
```java
@Notification(type = "delivery.arriving", fallback = {WHATSAPP, SMS},
              fallbackAfter = "PT2M")
```
WhatsApp first; if the provider hasn't confirmed delivery in two minutes, or the account has no
WhatsApp, SMS.

**Provider callbacks.** `/notifications/callbacks/{channel}` receives status updates, verified
by each provider's signature: delivered and read from WhatsApp, delivered and failed from SMS
providers, bounces and complaints from email providers. They update `notification_deliveries`,
so a WhatsApp notification read on the phone also counts as read in the inbox.

A channel that isn't installed, or has no credentials, is reported at startup with the keys to
set, not at send time.

### N3. The user decides
Preferences are per type and channel, and say both whether and how often:

| Setting | Values | Example |
| --- | --- | --- |
| Channel | On or off, per type | Order updates by push and email, not SMS |
| Frequency | Instantly, or gathered hourly, daily or weekly | Comments in a daily email, mentions instantly |
| Cap | At most N per day per channel, for the account | No more than 3 SMS a day, whatever sends them |
| Quiet hours | A window in the account's time zone, per channel | No push or SMS from 22:00 to 07:00 |
| Snooze | Everything paused for a time | "Pause notifications for 2 hours" |
| Mute | One key, for a time or for good | One chat conversation, or one order's updates |

- Defaults come from `@Notification`: `channels`, and
  `frequency = {INSTANT, DAILY}` for the choices a type offers. A type can let the account
  choose only some, such as security alerts that are always instant.
  `@Notification(required = true)` types can't be turned off, though they still keep the
  account's frequency for email.
- What's held by quiet hours, a snooze or a cap isn't lost: it's kept in the inbox, and sent
  when the window ends, gathered into one notification per channel. Over a cap, the rest of the
  day goes into the next digest.
- `urgent = true` on a type breaks through quiet hours, snoozes and caps; security alerts use it.
- An app can set organisation-wide defaults, such as a team's quiet hours, that each account can
  change.
- `GET /notifications/preferences` and `PUT ...` serve the settings screen, with every type's
  name, description, channels and frequencies from the build. The TypeScript client gets them
  typed.

### N4. Grouping, updating and withdrawing
- **Collapse:** notifications with the same key replace each other on a device. Ten messages in
  one conversation show as one notification that updates ("Ada: 10 new messages"), and one row
  in the inbox with a count.
- **Withdraw:** `notifications.withdraw(account, key)` marks them read in the inbox, and sends a
  silent push that clears them from the account's devices. The chat battery calls it when a
  conversation is read anywhere.
- **Delay:** `notify(..., Delivery.after(Duration.ofSeconds(3)))` waits before sending. If the
  notification stops mattering meanwhile, the sender calls `withdraw(account, key)`, and one still
  waiting is skipped as withdrawn. Chat uses it for messages read within seconds.
- **Badge:** each push carries the account's unread count from the inbox, where a collapsed key
  counts once.

### N5. Escalation and digests
- A type can escalate: in-app and push first, then email if it's still unread after a time
  (`@Notification(escalate = @Escalate(after = "PT1H", to = EMAIL))`).
- **Digests** carry what an account chose to get hourly, daily or weekly, and what quiet hours,
  snoozes and caps held. A digest goes at the time the account picks, in its time zone, as one
  email, push or message per channel, grouped by type. Items already read in the app are left
  out, and a digest with nothing left isn't sent.

### N6. Tracking each notification
Every delivery, one per notification, channel and device or address, moves through these
statuses, each with its time, kept in `notification_deliveries`:

| Status | Means |
| --- | --- |
| Queued | Waiting to send, for its delay, digest, fallback or the end of quiet hours |
| Sent | The provider accepted it, with the provider's message id |
| Delivered | The provider, or the device, confirmed it arrived |
| Read | The account saw it: opened in the inbox, a push tapped, WhatsApp read |
| Clicked | Its link was followed, where click tracking is on |
| Failed | The provider refused it or every retry failed, with the provider's reason |
| Bounced | An email address or phone number doesn't exist |
| Skipped | Not sent, with why: turned off, muted, no verified contact, over the cap, in a digest, read already, withdrawn |
| Expired | Its time to live passed before it could be sent |

Channels don't all report everything, and the records say what's known, not more:

| Channel | Delivered | Read |
| --- | --- | --- |
| In-app | When a client receives it live | Opened, or marked read |
| Mobile and web push | The client reports it when the push arrives | The client reports a tap |
| Email | Accepted by the receiving server | Opens only with an opt-in tracking pixel, which Apple Mail and others block; clicks with opt-in link tracking |
| SMS | The provider's delivery report, where the carrier gives one | Not known |
| WhatsApp | Yes | Yes, unless the person turned off read receipts |
| Telegram, Slack, Teams, Discord, webhooks | Sent only, or the endpoint's answer | Not known |

- The TypeScript client, and the Android and iOS snippets in the docs, report push received and
  opened to `POST /notifications/{id}/events`, so push delivery isn't a guess.
- Reading a notification anywhere marks it read everywhere: a WhatsApp read or a tapped push
  marks the inbox row, and withdraws it from other devices (N4).
- A notification's own status is the furthest any of its deliveries reached, so an app can ask
  `notifications.status(id)` or list an account's notifications with it.
- Each change emits an app event (`NotificationSent`, `NotificationDelivered`,
  `NotificationRead`, `NotificationFailed`, ...) and updates metrics by type, channel and
  status, so the Dev UI and the ops view can show send, delivery and read rates by type,
  channel and provider.
- Retries follow the queue's backoff, and respect `Retry-After`. A push token that FCM reports
  as unregistered is removed (ADR 0063); an address that bounces hard stops getting that
  channel until it's verified again.
- A limit per account and type (`marlin.notifications.rate`) stops a bug from sending a
  thousand pushes. Notifications over it stay in the inbox and are recorded as skipped.
- Records are kept for `marlin.notifications.keep` (90 days by default); open and click
  tracking are off unless the app turns them on, and the docs note the consent rules for them.

### N7. Seeing and testing it
- Each step emits an app event (ADR 0089): `NotificationSent`, `NotificationFailed`,
  `NotificationRead`. Metrics count sends by type, channel and status.
- A Dev UI section lists recent notifications with each delivery and why a channel was skipped,
  and sends any type to the dev user to preview it on every channel.
- In tests, `TestNotifications` records what would be sent, per channel, without calling a
  provider: `notifications.sent(OrderShipped.class)`. Each adapter is tested against a recorded
  copy of its provider's API, and callbacks with the provider's signatures.

### N8. In the TypeScript client
`marlin ts-client` (ADR 0033) gives frontends the battery's routes, typed like any others, and
these on top:
```ts
const inbox = api.notifications.inbox.subscribe({
  onChange({ items, unread }) {
    setBadge(unread);
    render(items);
  },
});

await api.notifications.read(id);          // or readAll(), or withdrawn by key
await api.notifications.enableWebPush();   // asks the browser, then registers
```
- **Notification types are typed.** Each `@Notification` record becomes a TypeScript type keyed
  by its type, so `item.type === "order.shipped"` narrows `item.data` to its fields.
- **The live inbox** runs on the server-sent events the client already streams (ADR 0064), and
  reconnects and resumes like any stream. `unread` is the same count the push badge uses.
- **Preferences** are typed from the build: every type with its channels, frequencies and
  whether it can be turned off, for a settings screen that never lists a type the app doesn't
  have.
- **Web push:** `enableWebPush()` asks the browser's permission, subscribes with the app's VAPID
  key, and registers the subscription. The client ships a service worker,
  `marlin-notifications-sw.js`, that shows each push, collapses by key, clears withdrawn ones,
  opens the notification's link on a tap, and reports delivered and opened to
  `POST /notifications/{id}/events`. Apps with a service worker of their own import its handler
  instead.
- **Firebase push:** `registerPushToken(token)` (ADR 0063) for the token, and
  `api.notifications.report(id, "delivered" | "opened")` for apps that handle pushes
  themselves. The docs give the Android (Kotlin) and iOS (Swift) snippets that report the same.
- **Contacts:** typed calls to add and verify an email, phone or WhatsApp number with a code,
  record consent, and link Telegram, for the screen where users choose where to be reached.

### N9. One app or many services
The same `notify` call works in a monolith and across services; configuration decides where
notifications are kept and sent.

**One app** (the default, `marlin.notifications.mode: local`). `marlin add notifications` puts
the tables, the inbox and preferences routes, the channels and provider callbacks in the app.
`notify` writes the notification in the caller's transaction, and the queue delivers it after
the commit, as N1 describes.

**A notifications service** (`mode: remote`). One app, such as `notifications-svc` in a
workspace, owns the tables, preferences, contacts, push tokens, channels, provider callbacks
and the live inbox. Other services keep calling `notify`, which then sends the notification to
that service instead of storing it:
- With Kafka (ADR 0036), `notify` writes to the outbox in the caller's transaction, so a
  rolled-back order still sends nothing, and the service being down only delays delivery. The
  service consumes the topic and drops a notification it has already seen, by id.
- Without Kafka, `notify` puts a job on the caller's Postgres queue (ADR 0020), which posts to
  the service by name after the commit and retries until it answers.
- `marlin add notifications --remote notifications-svc` sets up a service this way; moving
  from one app to a service later changes configuration, not the calls.

**Notification types** live in a library the services share, such as
`libs/notification-types` in the workspace. The senders and the notifications service depend on
it, so the build still rejects two records with one type, and the preferences screen lists every
type. Services that can't share a jar, in another language or repository, send the content
rendered, with the data as JSON; the service's templates can still replace it by type.

**What works the same in both.** Three things in N3 and N4 would only work in one process,
so they're defined to work in both:

| Instead of | Both modes use |
| --- | --- |
| A delay with an `unless(check)` lambda that queries the sender's tables | `Delivery.after(...)`, and the sender calling `withdraw(account, key)` when the notification stops mattering, such as a conversation read: one still waiting is skipped as withdrawn, one already sent is cleared from devices |
| The notifications side asking presence whether the account is online | The sender checking before it calls `notify`: chat knows who's connected, and a separate service can't see another service's sockets |
| The badge read from the sender's tables | The inbox's own unread count, where a collapsed key such as one conversation counts once |

**Who owns what across services.**
- Push tokens, contacts and consent are the notifications service's. Clients register tokens
  with it through the gateway (ADR 0066), which routes `/notifications/**` to it, so the
  TypeScript client's `api.notifications` is the same in both modes.
- Verified emails come from the token's `email` claim, or from `AccountCreated` and
  `EmailVerified` events the accounts service publishes; `AccountDeleted` removes an account's
  notifications, contacts and deliveries.
- N6's events (`NotificationRead`, `NotificationFailed`, ...) are app events (ADR 0089) in one
  app, and a Kafka topic from the service, for the services that care.

## How it fits with the other batteries
- **Firebase (ADR 0063)** delivers to devices and keeps tokens. It knows nothing about
  preferences.
- **Chat (ADR 0099)** decides when a message deserves a notification, then calls `notify` with
  the conversation as the key and a delay, and `withdraw` when the conversation is read. Muting,
  quiet hours, the badge and withdrawing are this battery's.
- **Presence (ADR 0096)** tells the sender whether an account is connected and looking, so it
  can skip the push. The sender checks, not this battery, so the same code works when
  notifications are a service of their own (N9).
- **Accounts and second factors** keep sending codes through `CodeSender`. Codes need to arrive
  now, whatever the account's preferences say, so they don't go through this battery.
- **The admin screen (ADR 0098)** can show an account's notifications and deliveries for
  support.

## Not doing
- Marketing campaigns, segments and A/B tests: those need consent rules and tools of their own.
- Replies from WhatsApp, Telegram or SMS as conversations: they arrive as `NotificationReplied`
  app events (ADR 0089), for the app to handle. Two-way support chat on WhatsApp is a battery of
  its own.
- Every provider in the world. The table covers the common ones; `NotificationChannel` is one
  method for the rest, and adapters can come from the community.

## Phases
1. N1 to N3: notification records, in-app with live updates, push through Firebase, email over
   SMTP, and preferences (channels, quiet hours, snooze and mutes), with `TestNotifications`,
   and N8's inbox, preferences, typed notifications and Firebase receipts.
2. N4, N6 and N5's digests: collapse, withdraw, delays, badges, frequency and digests, caps,
   tracking every status with push and in-app receipts, retries, bounces and rate limits. This
   is what the chat battery needs.
3. The other channels in N2: contacts and consent, SMS providers, WhatsApp, Telegram, web push,
   APNs, email providers' APIs, Slack, Teams, Discord, webhooks and custom channels, with
   fallbacks and provider callbacks feeding N6, and N8's web push service worker and contact
   calls.
4. N5's escalation and N7: the Dev UI section, metrics and dashboards, email open and click
   tracking.
5. N9's notifications service: `mode: remote` over the Kafka outbox or the queue,
   `marlin add notifications --remote`, the shared types library, and the account events.

## Consequences
- Features send notifications with one call, and users get one settings screen that covers
  them all.
- Chat, orders and security alerts follow the same quiet hours, mutes and unsubscribe rules.
- Every notification is a row, and every delivery another, which is fine for most apps; very
  high volumes need the keep period short.
- The chat battery waits for this battery's phase 2 instead of calling Firebase itself.

## As built (phase 1, 2027-01-01)
- marlin-notifications holds `Notifications` and its records; `marlin add notifications` needs
  postgres and security, and writes the migration, `NotificationsModule`, an `Announcement`
  type, `NotificationsController` and its test. The library's tests render the controller from
  the CLI's template, so what apps get is what's tested. The module sends push when the app
  provides `Push`, email when it provides `Mailer`, and uses the queue when it has one; adding
  those batteries later means adding `.push(push)`, `.mailer(mailer)` or `.queues(queues)`.
- The processor writes `<Record>_Notification` for each `@Notification` record and lists it in
  `META-INF/services`, which `Notifications` reads at startup, and adds a `notifications`
  section to `marlin-metadata.json`. Its checks: a record, `implements Notifiable`, a
  well-formed type, no two records with one type, and `emailTemplate` only with `EMAIL`.
- `emailTemplate` names the template on the annotation: jte templates are compiled, so the
  processor can't look for one by the type's name.
- `notify` writes in the caller's transaction and returns the id; channels run after the
  commit, on the queue (`marlin.notifications.queue`) or on a virtual thread. The inbox always
  keeps a notification: `IN_APP` can't be turned off or given quiet hours.
- Quiet hours and snoozes hold a delivery until they end and then send it; gathering held ones
  into a digest is phase 2. Ending a snooze early doesn't bring held deliveries forward.
- Live updates go to `notifications:<account>` through `EventChannels`: `notification.new`,
  `notification.read`, and `notification.unread` when the stream opens.
- `marlin.notifications.record-only: true`, allowed in the dev and test profiles only, keeps
  notifications and records what each channel would send in `recorded()`, a `TestNotifications`.
- `marlin ts-client` types `InboxItem` as a union on `type`, so `item.data` has the record's
  fields. Not in phase 1: a live inbox helper in the client, one-click unsubscribe links, and
  the Dev UI section (phase 4).

## As built (phase 2, 2027-01-01)
- Phase 2's columns and tables went into `marlin_notifications.sql`, since no release had it yet:
  `count`, `replaced_by`, `withdrawn_at` and `expires_at` on notifications; the account, type,
  due time, `gathered` flag and per-status times on deliveries; `frequency` on preferences; the
  digest time and day on settings; `notification_caps` and `notification_bounces`.
- Collapse: a notification with a key replaces the account's unread one with that key, under an
  advisory lock per account and key. The new row has `count`, the inbox leaves out replaced rows,
  and the unread count counts a key once. `Notifiable.content(locale, count)` says what a group
  shows. Reading a notification reads the older ones it replaced. The key groups across types.
- `Delivery` has `key`, `delay` (up to a day) and `ttl`, with `Delivery.key(...)`,
  `Delivery.after(...)` and the withers `withKey`, `withDelay` and `withTtl`. A delayed delivery
  is `QUEUED` from the start, with when it's due; the inbox has the notification at once.
- `withdraw(account, key)` marks the key's notifications read and withdrawn, so waiting
  deliveries are skipped as `withdrawn`. Reading, withdrawing and read-all send a silent push only
  when a push reached a device: `NotificationChannel.withdraw(Withdrawal)`, a default no-op, with
  data `withdraw`, `notificationIds` or `all`, and the badge. The silent push goes once, on a
  virtual thread, not on the queue.
- Every push carries `badge` and `aps.badge`. The inbox has a delivery row of its own, `SENT` on
  notify, `DELIVERED` when a client reports it with `"channel": "IN_APP"`, `READ` when read.
- `@Notification(frequency = ...)` offers the frequencies, the first the default, `{INSTANT,
  DAILY}` when left out. The processor fails the build for an empty list, and for an urgent type
  that offers more than `INSTANT`; an urgent type that leaves it out offers only `INSTANT`. The
  metadata lists each type's frequencies.
- Quiet hours, snoozes, a non-instant frequency and a cap all gather a delivery: `QUEUED`,
  `gathered`, with a due time, and one queue job per account, channel and time (the job id
  dedupes). The digest re-checks each delivery, sends one left as itself, and otherwise sends one
  message with the gathered items (`Outgoing.items`, `type` null), each delivery `SENT` with
  `in a digest of N`. It runs in a transaction under an advisory lock per account and channel.
  `Builder.digests(...)` writes a digest's content; `Digest.standard` lists titles by type.
- Over a cap, deliveries wait for the next day's digest time. Caps count messages sent today in
  the account's time zone, a digest as one. Urgent types pass quiet hours, snoozes, caps and
  frequencies, not the rate limit.
- `marlin.notifications.rate.per-hour` (100) skips deliveries over the limit per account, type
  and channel. A `Failed` with `retryAfter` re-queues the job after it, up to an hour, instead of
  the queue's backoff. `NotificationChannel.Bounced` records `BOUNCED` and a row in
  `notification_bounces`, which skips the channel until `clearBounce`; the email channel treats
  permanent SMTP replies with a 5.1.x status, or 550, 551 or 553 with words such as "user unknown",
  as bounces.
- `DeliveryStatus` has a `DeliveryState` enum and the sent, delivered and read times;
  `status(id)` is the furthest delivery. `CLICKED` waits for link tracking in phase 4.
- `record-only` schedules nothing that waits: `sendDue()` sends delayed deliveries and digests
  due at the clock's time, for tests, and after a restart without marlin-queue, where waiting work
  is scheduled in memory. `TestNotifications` adds `digests()`, `withdrawn()`, and `count` and
  `unread` on each `Sent`.
- Not in phase 2: app events per status (with phase 4's metrics), organisation-wide defaults, and
  escalation.
