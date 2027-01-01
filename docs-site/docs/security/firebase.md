---
title: Firebase Auth and App Check
sidebar_label: Firebase Auth and App Check
---

# Firebase Auth and App Check

`marlin add firebase` adds `marlin-firebase`, for apps whose clients already use Firebase:

- **Sign-in.** Callers sign in with the ID token the Firebase client SDK gives them. Custom claims
  give roles.
- **App Check.** A guard lets a route answer only the genuine app.
- **Accounts (optional).** Each Firebase user can be a marlin-accounts account.
- **Users.** `FirebaseAuth` makes custom tokens and session cookies, disables users, ends their
  sessions and sets their custom claims.

Push messages through Firebase Cloud Messaging have [their own page](../techniques/push-messages.md).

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
`__session` to the backend.

To make one, the client signs in with the Firebase SDK and sends its fresh ID token once;
`FirebaseAuth` exchanges it for the cookie's value, which needs credentials:

```java
@Controller("/session")
public class SessionController {

    private final FirebaseAuth firebaseAuth;

    public SessionController(FirebaseAuth firebaseAuth) {
        this.firebaseAuth = firebaseAuth;
    }

    public record SignIn(@NotBlank String idToken) {
    }

    @Public
    @Post
    public Response<Void> signIn(@Body SignIn body) {
        String value = firebaseAuth.sessionCookie(body.idToken(),
            Duration.ofDays(5));
        return Response.noContent().cookie(
            Cookie.of("__session", value).maxAge(Duration.ofDays(5)));
    }
}
```

A session cookie lasts from 5 minutes to 2 weeks, and Firebase makes one only from an ID token
signed in the last 5 minutes.

## The Auth emulator

`firebase emulators:start` sets `FIREBASE_AUTH_EMULATOR_HOST`, and the emulator's tokens aren't
signed. With the variable set, they're accepted in the `dev` and `test` profiles. Their claims
are still checked. In any other profile the app doesn't start:

```text
FIREBASE_AUTH_EMULATOR_HOST is set (localhost:9099), and the Auth emulator's
  tokens aren't signed, so anyone could sign in as anyone. Unset
  FIREBASE_AUTH_EMULATOR_HOST outside the dev and test profiles.
```

## Revoked tokens

A Firebase ID token works until it expires, an hour after it's issued, even when the user is
disabled meanwhile. To refuse tokens at once, turn on `check-revoked`:

```yaml
marlin:
  firebase:
    auth:
      check-revoked: true
```

Each sign-in then also asks Firebase whether the user was deleted or disabled, or had their
sessions ended after they signed in, and remembers the answer for a minute. Changes made through
the app's own `FirebaseAuth` apply at once; changes in the Firebase console, within the minute.
It calls Google, so it needs credentials.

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

## Custom tokens

An app that signs users in itself can hand them to Firebase, so Firestore's and Storage's
security rules see them. `customToken` signs a token as the project's service account:

```java
@Authenticated
@Post("/firebase-token")
public Map<String, String> firebaseToken(@CurrentUser Principal caller) {
    String token = firebaseAuth.customToken(caller.subject(),
        Map.of("roles", List.copyOf(caller.roles())));
    return Map.of("token", token);
}
```

The client signs in with `signInWithCustomToken(getAuth(), token)` within the hour, and the
claims are in `request.auth.token` in security rules. On Google Cloud, without a key, the IAM
Credentials API signs the token: grant the service account the Service Account Token Creator role
on itself.

## Managing users

`firebaseAuth.users()` is a small client for what a backend needs:

| Call | Does |
| --- | --- |
| `get(uid)` | The user: email, disabled, custom claims, providers, when they signed in |
| `disable(uid)`, `enable(uid)` | Stops or allows their sign-in |
| `revokeTokens(uid)` | Ends every session; with `check-revoked`, their tokens are refused at once |
| `setClaims(uid, claims)` | Replaces their custom claims, in their next ID token |
| `mergeClaims(uid, changes)` | Sets these claims and keeps the others; `null` removes one |
| `delete(uid)` | Deletes them; `false` when there was none |

Claims are 1000 characters of JSON at most, and can't use the names Firebase sets itself, such as
`sub` or `exp`. The client sees new claims at once with `getIdToken(true)`.

**Roles in claims.** With `marlin add access`, `RoleClaims` copies the roles the app grants into
each user's claims, so security rules and `@Roles` agree:

```java
@Provides
static DatabaseAccessSource accessSource(Db db, Config config,
                                         FirebaseAuth firebaseAuth) {
    return DatabaseAccessSource.builder(db).fromConfig(config)
        .onRolesChanged(RoleClaims.mirror(firebaseAuth.users()))
        .build();
}
```

Each `grantRole` or `revokeRole` writes the user's granted roles into the `roles` claim and keeps
their other claims. When Firebase users are linked to accounts, add
`.linkedAccounts(new DatabaseExternalIdentityStore(db))`, so each account's roles go to its
Firebase user. If Firebase can't be reached, the grant still stands, the Dev UI and the log say
so, and the next change copies all the roles again.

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

## Credentials

Checking ID tokens and App Check tokens needs none. Calls to Google need an access token: spending
a limited-use token, `FirebaseAuth`, `check-revoked` and push messages:

- **On Google Cloud** (Cloud Run, GKE, Compute Engine), leave `FIREBASE_CREDENTIALS` empty and
  the metadata server gives one.
- **Elsewhere,** set `FIREBASE_CREDENTIALS` to a service account key's JSON, or the path to its
  file (Project settings, Service accounts, Generate new private key). Keep it in `.env` or the
  app's [secrets](../overview/configuration.md#secrets), never in the repository.

An access token is reused until a minute before it expires.

## In the Dev UI

The Firebase section shows the project, what's in use, and the last 50 checks: ID tokens,
session cookies and App Check tokens, each with the uid or app id, or why it was refused; the
custom tokens, session cookies and user changes the app made; and pushes with FCM's answer.
Tokens are never shown.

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

`FIREBASE.auth()` builds a `FirebaseAuth` whose users are kept in the test. As in Firebase, a
user exists once they've signed in: each `FIREBASE.idToken(uid)` adds its user, and carries the
claims set for them:

```java
FirebaseAuth firebaseAuth = FIREBASE.auth().build();
FIREBASE.idToken("uid-ada");                    // adds the user
firebaseAuth.users().setClaims("uid-ada",
    Map.of("roles", List.of("admin")));
String admin = FIREBASE.idToken("uid-ada");     // roles: [admin]
```

`FIREBASE.push()` does the same for [push messages](../techniques/push-messages.md#testing).

## Compared with the Admin SDK

| | Spring Boot or NestJS with the Admin SDK | Marlin |
| --- | --- | --- |
| Dependency | `firebase-admin`, with Google's HTTP and JSON stack | `marlin-firebase` on JDK HTTP and Marlin's JWT code |
| Checking ID tokens | `verifyIdToken` in a filter or guard you write | `FirebaseAuthenticator`, a provider |
| Roles from custom claims | Read and mapped by hand | `roles-claim`, read by `@Roles` |
| App Check | `appCheck().verifyToken` in middleware | `@UseGuards(AppCheck.class)` |
| Limited-use tokens | `verifyToken(token, {consume: true})` | `@UseGuards(LimitedUseAppCheck.class)` |
| Credentials to check tokens | Initialised with a service account | None, the project id only |
| Revoked tokens | `verifyIdToken(token, true)`, a call each time | `check-revoked`, remembered for a minute |
| Roles in claims | Written by hand after each change | `RoleClaims` on marlin-access |
| Custom tokens on Google Cloud | IAM signing, set up in code | The same, from the metadata server |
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

- **A disabled user's token**, with `check-revoked`, gets 401:

  ```text
  This Firebase user is disabled, so their Firebase ID token isn't accepted.
    Enable them in the Firebase console or with users().enable(uid).
  ```

- **A token from before `revokeTokens`**, with `check-revoked`, gets 401 `This Firebase ID token
  was revoked: the user's sessions were ended after they signed in. Sign in again.`
- **Making a session cookie from an old ID token** gets 401:

  ```text
  Firebase refused the ID token (INVALID_ID_TOKEN). Sign in again in the client
    and send the new ID token; session cookies are made from tokens signed in
    the last 5 minutes.
  ```

- **A claim Firebase sets itself**, or more than 1000 characters of claims, throws:

  ```text
  A custom token can't set the claim sub, which Firebase sets itself. Name it
    something else, such as app_sub.
  ```

- **Signing on Google Cloud without the role** gets 503, naming the Service Account Token Creator
  role. **A service account without Firebase rights** gets 503 naming the Firebase Authentication
  Admin role.
- **Google's keys can't be fetched** on the first request: 503, and the keys already fetched keep
  working through later outages.

## Not here yet

- App Check results as a risk signal for
  [Devices and networks](devices-and-networks.md) (ADR 0059).
- Creating users, importing them, and email action links: Firebase's client SDKs and console do
  those.

## Related pages

- [Sign-in](sign-in.md): authenticators and how routes ask them.
- [Accounts](accounts.md): the accounts Firebase users can be.
- [OAuth2 and OIDC sign-in](social-sign-in.md): the identities table linked accounts use.
- [Access rules](access-rules.md): `@Roles` and `@Permission`.
- [Devices and networks](devices-and-networks.md): what App Check doesn't say about a device.
- [Push messages (FCM)](../techniques/push-messages.md): notifications to the same users'
  devices.
