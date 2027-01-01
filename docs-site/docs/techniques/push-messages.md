---
title: Push messages (Firebase Cloud Messaging)
sidebar_label: Push messages (FCM)
---

# Push messages (Firebase Cloud Messaging)

`Push` sends notifications to phones and browsers through Firebase Cloud Messaging (FCM): to one
device, to every device an account registered, to a topic, or to a condition. It comes with
`marlin add firebase`, calls FCM's HTTP v1 API without the Firebase Admin SDK, and retries
through marlin-queue when FCM is busy.

## Quick start

```bash
marlin add postgres firebase
```

In an app with a database, `marlin add firebase` also writes `firebase/PushModule.java`,
`PushTokensController`, its test, and the `marlin_push_tokens` migration. Clients register the
token FCM gives them after sign-in, and the app sends to accounts:

```ts
const token = await getToken(getMessaging(), { vapidKey });
await api.pushTokens.register({ body: { token, platform: "web" } });
```

| Route | Does |
| --- | --- |
| `POST /me/push-tokens` | Keeps the caller's device token, with `platform` `android`, `ios` or `web` |
| `DELETE /me/push-tokens?token=...` | Removes it, at sign-out; 404 when the caller has no such token |

A token belongs to one account: registering it for another moves it, since the device changed
hands.

## Sending

Inject `Push` to send:

```java
@Injectable
public class OrderNotices {

    private final Push push;

    public OrderNotices(Push push) {
        this.push = push;
    }

    public List<PushResult> shipped(String accountId, String orderId) {
        PushMessage message = PushMessage.builder()
            .notification("Order shipped",
                "Order " + orderId + " is on its way")
            .data("orderId", orderId)
            .ttl(Duration.ofHours(4))
            .collapseKey("order-" + orderId)
            .build();
        return push.sendToAccount(accountId, message);
    }
}
```

`sendToAccount` sends to each of the account's devices, 16 at once
(`marlin.firebase.push.concurrency`), through FCM's HTTP v1 API. `send` takes a message with its
own target: `.token(...)`, `.topic("news")` or `.condition("'news' in topics")`.

| `PushMessage.Builder` | Becomes, in FCM's message |
| --- | --- |
| `notification(title, body)`, `image(url)` | `notification` |
| `data(key, value)` | `data`; FCM carries strings only |
| `ttl(duration)` | `android.ttl`, APNs `apns-expiration`, web push `TTL` |
| `collapseKey(key)` | `android.collapse_key`, `apns-collapse-id`, web push `Topic` |
| `highPriority()` | `android.priority`, `apns-priority: 10`, web push `Urgency` |
| `android(...)`, `apns(...)`, `webpush(...)` | Fields added to or replacing those above |

## What FCM answers

**Each send returns what FCM answered:** `PushResult.Sent` with FCM's message name,
`PushResult.Unregistered` when the token no longer reaches a device (it's deleted from
`marlin_push_tokens`), or `PushResult.Failed` with the status and FCM's code. `retryable()` is
true when FCM was busy or down.

## Through the queue

**Through the queue.** With `marlin add queue`, `PushModule` passes the app's `Queues`, and
`push.queueToAccount(accountId, message)` returns at once. The `marlin.push` queue sends it, and
what FCM couldn't take (429 or 5xx) is sent again after FCM's `Retry-After`, or a wait that
doubles from 10 seconds, up to five times.

## Topics

**Topics.** `push.subscribe("news", tokens)` and `push.unsubscribe(...)` change a topic's
devices, a thousand tokens per request; the answer counts them and lists the tokens FCM refused.

## Credentials

Sending calls Google, so `Push` needs `FIREBASE_CREDENTIALS` or Google Cloud's own, as
[Firebase Auth and App Check](../security/firebase.md#credentials) describes. `marlin doctor`
warns when the app sends pushes and `.env` sets none.

## In the Dev UI

The Firebase section lists each push with FCM's answer. A push to a device shows the token's
last six characters, never the whole token.


## Testing

`FakeFirebase.push()` builds a `Push` that keeps messages instead of sending them, and needs no
credentials. `unregister(token)` makes FCM answer that a device is gone:


```java
@Test
void theBuyerHearsTheOrderShipped() {
    PushTokens tokens = new InMemoryPushTokens();
    Push push = FIREBASE.push().tokens(tokens).build();
    try (TestApp app = TestApp.builder(AppModule.class)
            .override(Push.class, push)
            .start()) {
        tokens.register("acc-ada", "token-phone", "android",
            Instant.now());
        app.client().as(TestUser.of("acc-ada"))
            .post("/orders/1042/ship", Map.of());
        PushMessage sent =
            FIREBASE.pushedTo("token-phone").getFirst();
        assertEquals("Order shipped", sent.title());
    }
}
```

`pushed()` lists every message with its target, `subscribers(topic)` the tokens on a topic, and
`clearPushed()` forgets them between tests.

## Compared with the Admin SDK

| | Spring Boot or NestJS with the Admin SDK | Marlin |
| --- | --- | --- |
| Sending | `messaging().send(...)` | `push.send(...)`, or `sendToAccount` for every device |
| Retries | By hand | Through marlin-queue, after FCM's `Retry-After` |
| Devices' tokens | A table you design | `marlin_push_tokens` and `/me/push-tokens` |
| Tokens that stopped working | Found and deleted by hand | Deleted when FCM says so |
| Tests | Mocks | `FakeFirebase.push()`, no network |

## When it fails

- **A device's token is gone** (the app was uninstalled, or the token belongs to another
  project): the send answers `PushResult.Unregistered`, and the token is deleted.
- **A message with two targets** fails to build:

  ```text
  A push message goes to one of a token, a topic or a condition, not 2 of them.
    Send it once for each.
  ```

- **A topic named with its prefix** throws:

  ```text
  A topic name uses letters, digits and -_.~% only, without /topics/, not
    /topics/news.
  ```

- **Removing a token the caller doesn't have** gets 404 `You have no such push token. Register
  it with POST /me/push-tokens.`
- **No credentials outside Google Cloud:** each send answers `Failed` with `NO_ACCESS_TOKEN`, and
  `marlin doctor` warns before that.

## Not here yet

- Removing a device's push token when it's signed out remotely from
  [Devices and networks](../security/devices-and-networks.md).
- SMS and the other channels beside push and email in [Notifications](notifications.md)
  (ADR 0101, phase 3).

## Related pages

- [Firebase Auth and App Check](../security/firebase.md): sign-in and the credentials.
- [Background jobs and queues](queues.md): the queue `queueToAccount` sends through.
- [Mail](mail.md): the other way the app reaches people.
- [Notifications](notifications.md): an inbox, push and email, with each account's settings.
