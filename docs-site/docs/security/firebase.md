---
title: Firebase Auth, App Check and Cloud Messaging
sidebar_label: Firebase Auth, App Check and FCM
---

# Firebase Auth, App Check and Cloud Messaging

`marlin add firebase` adds `marlin-firebase`, for apps whose clients already use Firebase:

- **Sign-in.** Callers sign in with the ID token the Firebase client SDK gives them. Custom claims
  give roles.
- **App Check.** A guard lets a route answer only the genuine app.
- **Accounts (optional).** Each Firebase user can be a marlin-accounts account.
- **Push messages.** `Push` sends to devices through Firebase Cloud Messaging (FCM).

It doesn't use the Firebase Admin SDK. Tokens are checked against Google's public keys with the
JWT code Marlin already has, so checking them needs no credentials, only the project id.

## Quick start

```bash
marlin add firebase
```

It writes `firebase/FirebaseModule.java`, the `marlin.firebase` settings, and
`FIREBASE_PROJECT_ID`, `FIREBASE_PROJECT_NUMBER` and `FIREBASE_CREDENTIALS` in `.env.example`.
Set the first two from the Firebase console's project settings:

```yaml
marlin:
  firebase:
    project-id: ${FIREBASE_PROJECT_ID:}
    project-number: ${FIREBASE_PROJECT_NUMBER:}
    credentials: ${FIREBASE_CREDENTIALS:}
    auth-emulator-host: ${FIREBASE_AUTH_EMULATOR_HOST:}
    auth:
      # session-cookie: __session
      roles-claim: roles
      permissions-claim: permissions
```

The module provides the authenticator, and every route that isn't `@Public` accepts Firebase
users:

```java
@Module(exports = {FirebaseAuthenticator.class, AppCheck.class,
    LimitedUseAppCheck.class})
public final class FirebaseModule {

    @Provides
    static FirebaseAuthenticator firebase(Config config) {
        return FirebaseAuthenticator.builder().fromConfig(config).build();
    }
    // AppCheck and LimitedUseAppCheck follow
}
```

The client sends its ID token as a bearer token:

```ts
const token = await getAuth().currentUser!.getIdToken();
await fetch("/orders", { headers: { Authorization: `Bearer ${token}` } });
```

## Who the caller is

The caller's subject is the Firebase uid. `FirebaseUser.of(principal)` reads the rest of the
token:

```java
@Authenticated
@Get("/me")
public Profile me(@CurrentUser Principal caller) {
    FirebaseUser user = FirebaseUser.of(caller).orElseThrow();
    return new Profile(user.uid(), user.email(), user.signInProvider());
}
```

| `FirebaseUser` | From the token |
| --- | --- |
| `uid()` | `sub` |
| `email()`, `emailVerified()` | `email`, `email_verified` |
| `name()`, `picture()`, `phoneNumber()` | `name`, `picture`, `phone_number` |
| `signInProvider()` | `firebase.sign_in_provider`: `password`, `google.com`, `phone`... |
| `tenant()` | `firebase.tenant`, with Identity Platform tenants |

**Roles come from custom claims.** Set them with the Admin SDK or the Firebase CLI, such as
`{"roles": ["admin"]}`, and `@Roles("admin")` reads them. `roles-claim` and `permissions-claim`
name other claims, or a nested one such as `app.roles`.

**A token is accepted when** it's signed with one of Google's keys, `iss` is
`https://securetoken.google.com/<project-id>`, `aud` is the project id, it hasn't expired, and
`iat` and `auth_time` aren't in the future. Google's keys are fetched once, cached, and fetched
again when they rotate.

## Beside the app's own tokens

An app can sign callers in with Firebase and with its own tokens, such as marlin-accounts'.
`FirebaseAuthenticator` leaves bearer tokens from other issuers to the other authenticators. When
an authenticator refuses a token, Marlin still asks the ones after it, so the order of
providers doesn't matter. When none accepts it, the 401 says what each found wrong:

```text
Invalid bearer token: it isn't a signed JWT (header.payload.signature).
  Invalid Firebase ID token: it isn't a signed JWT
  (header.payload.signature).
```

## Session cookies

Server-rendered pages can sign in with a Firebase session cookie instead:

```yaml
marlin:
  firebase:
    auth:
      session-cookie: __session
```

The cookie is checked against the session cookie keys, with `iss`
`https://session.firebase.google.com/<project-id>`. Firebase Hosting passes only the cookie named
`__session` to the backend. Making session cookies needs credentials and comes with user
management (phase 3).

## The Auth emulator

`firebase emulators:start` sets `FIREBASE_AUTH_EMULATOR_HOST`, and the emulator's tokens aren't
signed. With the variable set, they're accepted in the `dev` and `test` profiles. Their claims
are still checked. In any other profile the app doesn't start:

```text
FIREBASE_AUTH_EMULATOR_HOST is set (localhost:9099), and the Auth emulator's
  tokens aren't signed, so anyone could sign in as anyone. Unset
  FIREBASE_AUTH_EMULATOR_HOST outside the dev and test profiles.
```

## Firebase users as accounts

With marlin-accounts and marlin-oauth2, each Firebase user can be an account. The account's id
is then the caller's subject, and its roles apply.

```java
@Provides
static FirebaseAuthenticator firebase(Config config, Accounts accounts,
        Db db) {
    return FirebaseAuthenticator.builder().fromConfig(config)
        .linkAccounts(accounts, new DatabaseExternalIdentityStore(db))
        .build();
}
```

How each sign-in finds the account:

- **A linked user** signs in to its account.
- **A new user with a verified email** gets a new account without a password, linked as provider
  `firebase` in `marlin_external_identities`.
- **An email that already has an account** isn't linked by the email alone: the answer is 409.
  The owner signs in to that account and links Firebase to it:

```java
@Authenticated
@Controller("/me/firebase")
public class FirebaseLinkController {

    public record Link(String idToken) {
    }

    private final FirebaseAuthenticator firebase;

    public FirebaseLinkController(FirebaseAuthenticator firebase) {
        this.firebase = firebase;
    }

    @Post
    @Status(204)
    public void link(@CurrentUser Principal caller, @Body Link link) {
        firebase.link(caller.subject(), link.idToken());
    }
}
```

The caller here signed in with the app's own token, and `link` checks the ID token as sign-in
does. `FirebaseUser.of(caller)` still reads the Firebase claims of a linked caller.

## App Check

App Check proves that a request comes from the genuine app, through Play Integrity, App Attest,
DeviceCheck or reCAPTCHA. Put the guard on a controller or route:

```java
@Public
@UseGuards(AppCheck.class)
@Post("/sign-up")
public Account signUp(@Body SignUp request, Context ctx) {
    String app = AppCheck.app(ctx).orElseThrow();   // 1:123:android:abc
    ...
}
```

The client sends the token in `X-Firebase-AppCheck`:

```ts
const { token } = await getToken(appCheck);
await fetch("/sign-up", { method: "POST", body,
  headers: { "X-Firebase-AppCheck": token } });
```

The token must be signed with App Check's keys, with `iss`
`https://firebaseappcheck.googleapis.com/<project-number>` and `aud` including
`projects/<project-number>`. A missing or invalid token gets 401 before the handler runs. App
Check doesn't say whether a device is rooted, so it doesn't replace
[device checks](devices-and-networks.md).

**Limited-use tokens work once.** For sensitive routes such as payments, use
`@UseGuards(LimitedUseAppCheck.class)`, and have the client send `getLimitedUseToken(appCheck)`.
The guard checks the token, then spends it at Firebase, so a captured token can't be sent again.
Spending a token calls Google, so it needs credentials.

## Push messages (Cloud Messaging)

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
hands. Inject `Push` to send:

```java
@Injectable
public class OrderNotices {

    private final Push push;

    public OrderNotices(Push push) {
        this.push = push;
    }

    public List<PushResult> shipped(String accountId, String orderId) {
        PushMessage message = PushMessage.builder()
            .notification("Order shipped", "Order " + orderId + " is on its way")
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

**Each send returns what FCM answered:** `PushResult.Sent` with FCM's message name,
`PushResult.Unregistered` when the token no longer reaches a device (it's deleted from
`marlin_push_tokens`), or `PushResult.Failed` with the status and FCM's code. `retryable()` is
true when FCM was busy or down.

**Through the queue.** With `marlin add queue`, `PushModule` passes the app's `Queues`, and
`push.queueToAccount(accountId, message)` returns at once. The `marlin.push` queue sends it, and
what FCM couldn't take (429 or 5xx) is sent again after FCM's `Retry-After`, or a wait that
doubles from 10 seconds, up to five times.

**Topics.** `push.subscribe("news", tokens)` and `push.unsubscribe(...)` change a topic's
devices, a thousand tokens per request; the answer counts them and lists the tokens FCM refused.

**Credentials.** Sending calls Google, so `Push` needs `FIREBASE_CREDENTIALS` or Google Cloud's
own. `marlin doctor` warns when the app sends pushes and `.env` sets none. Without credentials,
each send answers `Failed` with code `NO_ACCESS_TOKEN`.

## Credentials

Checking ID tokens and App Check tokens needs none. Calls to Google, such as spending a
limited-use token or sending a push message, need an access token:

- **On Google Cloud** (Cloud Run, GKE, Compute Engine), leave `FIREBASE_CREDENTIALS` empty and
  the metadata server gives one.
- **Elsewhere,** set `FIREBASE_CREDENTIALS` to a service account key's JSON, or the path to its
  file (Project settings, Service accounts, Generate new private key). Keep it in `.env` or the
  app's [secrets](../overview/configuration.md#secrets), never in the repository.

An access token is reused until a minute before it expires.

## In the Dev UI

The Firebase section shows the project, what's in use, and the last 50 checks: ID tokens,
session cookies and App Check tokens, each with the uid or app id, or why it was refused, and
pushes with FCM's answer. Tokens are never shown; a push to a device shows its token's last six
characters.

## Testing

`FakeFirebase` issues ID tokens, session cookies and App Check tokens signed with a key made for
the test, and gives an authenticator and guard that trust them. Nothing calls Google:

```java
class OrdersControllerTest {

    private static final FakeFirebase FIREBASE =
        FakeFirebase.project("demo-test", "1");

    @Test
    void aFirebaseUserPlacesAnOrder() {
        try (TestApp app = TestApp.builder(AppModule.class)
                .override(FirebaseAuthenticator.class,
                    FIREBASE.authenticator().build())
                .override(AppCheck.class, FIREBASE.appCheck())
                .start()) {
            String admin = FIREBASE.idToken("uid-ada",
                Map.of("roles", List.of("admin")));
            TestResponse placed = app.client()
                .withHeader("Authorization", "Bearer " + admin)
                .withHeader(AppCheck.HEADER,
                    FIREBASE.appCheckToken("1:1:android:abc"))
                .post("/orders", Map.of("sku", "TEA-1"));
            assertEquals(201, placed.status(), placed.body());
        }
    }
}
```

`marlin add firebase` sets `project-id: demo-test` and `project-number: "1"` in
`application-test.yml`, so tests start without the real project. Tests that don't check Firebase
itself can sign in with `@WithUser` as usual.

`FIREBASE.push()` builds a `Push` that keeps messages instead of sending them, and needs no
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
| Dependency | `firebase-admin`, with Google's HTTP and JSON stack | `marlin-firebase` on JDK HTTP and Marlin's JWT code |
| Checking ID tokens | `verifyIdToken` in a filter or guard you write | `FirebaseAuthenticator`, a provider |
| Roles from custom claims | Read and mapped by hand | `roles-claim`, read by `@Roles` |
| App Check | `appCheck().verifyToken` in middleware | `@UseGuards(AppCheck.class)` |
| Limited-use tokens | `verifyToken(token, {consume: true})` | `@UseGuards(LimitedUseAppCheck.class)` |
| Credentials to check tokens | Initialised with a service account | None, the project id only |
| Push messages | `messaging().send(...)`, retries by hand | `Push`, retried through marlin-queue |
| Devices' tokens | A table you design | `marlin_push_tokens` and `/me/push-tokens` |
| Tests | The emulator, or mocks | `FakeFirebase`, no network |

## When it fails

- **An expired token** gets 401 `Invalid Firebase ID token: the token expired.` The client SDK
  refreshes tokens on its own; send the one `getIdToken()` gives each time.
- **A token from another project** is left to the app's other authenticators, so the 401 comes
  from them or says how to sign in. Check `marlin.firebase.project-id`.
- **No App Check token** gets 401:

  ```text
  This route needs an App Check token. Send the X-Firebase-AppCheck header with
    a token from Firebase App Check's getToken() in the client.
  ```

- **A limited-use token sent twice** gets 401:

  ```text
  This App Check token was already used, and this route takes each limited-use
    token once. Get a new one with getLimitedUseToken() and send the request
    again.
  ```

- **Linking a user without a verified email** gets 403:

  ```text
  This Firebase user has no verified email, so no account can be made for it.
    Verify the email in Firebase (sendEmailVerification()), then sign in again.
  ```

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
- **Google's keys can't be fetched** on the first request: 503, and the keys already fetched keep
  working through later outages.

## Not here yet

- Custom tokens, user management, making session cookies, checking revoked tokens, and roles
  mirrored into custom claims (phase 3 of
  [ADR 0063](https://github.com/blackmarlin-dev/black-marlin/blob/main/docs/adr/0063-firebase.md)).
- Removing a device's push token when it's signed out remotely from
  [Devices and networks](devices-and-networks.md).
- Notifications through FCM beside mail, SMS and the in-app inbox, with each person's choices
  (ADR 0101).

## Related pages

- [Sign-in](sign-in.md): authenticators and how routes ask them.
- [Accounts](accounts.md): the accounts Firebase users can be.
- [OAuth2 and OIDC sign-in](social-sign-in.md): the identities table linked accounts use.
- [Access rules](access-rules.md): `@Roles` and `@Permission`.
- [Devices and networks](devices-and-networks.md): what App Check doesn't say about a device.
- [Background jobs and queues](../techniques/queues.md): the queue `queueToAccount` sends
  through.
