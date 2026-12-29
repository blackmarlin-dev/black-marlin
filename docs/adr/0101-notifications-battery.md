# 0101. Notifications: one `notify`, every channel, the user's own settings

**Status:** Proposed, after launch · **Date:** 2026-12-30 · **Builds on:** [0020](0020-queue-with-postgres-redis-and-memory-stores.md), [0022](0022-templates-jte-and-handlebars-behind-view.md), [0023](0023-mail-rendered-now-sent-by-smtp-or-the-queue.md), [0059](0059-devices-and-risk.md), [0060](0060-batteries.md), [0063](0063-firebase.md), [0064](0064-server-sent-events.md), [0089](0089-in-process-events.md), [0072](0072-mfa-and-one-time-codes-as-features.md), [0033](0033-typescript-client.md)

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
- **Delay:** `notify(..., Delivery.after(Duration.ofSeconds(3)).unless(check))` waits, then runs
  `check` before sending. Chat uses it to skip what was read in the meantime.
- **Badge:** each push carries the account's unread count from the inbox.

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

## How it fits with the other batteries
- **Firebase (ADR 0063)** delivers to devices and keeps tokens. It knows nothing about
  preferences.
- **Chat (ADR 0099)** decides when a message deserves a notification, then calls `notify` with
  the conversation as the key, a delay and an unread check. Muting, quiet hours, the badge and
  withdrawing are this battery's.
- **Presence (ADR 0096)** lets a type skip push for an account that's connected and looking:
  `Delivery.unlessOnline()`.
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

## Consequences
- Features send notifications with one call, and users get one settings screen that covers
  them all.
- Chat, orders and security alerts follow the same quiet hours, mutes and unsubscribe rules.
- Every notification is a row, and every delivery another, which is fine for most apps; very
  high volumes need the keep period short.
- The chat battery waits for this battery's phase 2 instead of calling Firebase itself.
