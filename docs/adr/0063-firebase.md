# 0063. Firebase

**Status:** Built · **Date:** 2026-12-24 · **Builds on:** [0059](0059-devices-and-risk.md), [0060](0060-batteries.md)

## Context
Many mobile and web apps start on Firebase. The client signs users in with Firebase
Authentication, receives push messages through Firebase Cloud Messaging (FCM), and proves it's
the genuine app with App Check. When those apps need a real backend, the backend has to:
- trust Firebase ID tokens as its sign-in;
- send push messages to the devices and topics it knows about;
- refuse requests that don't come from the genuine app;
- sometimes mint tokens or set claims that Firebase's security rules read.

Today a Marlin app does this with Google's Firebase Admin SDK for Java. That SDK brings Google's
HTTP and JSON stack, Guava, gRPC and Firestore's client, and it looks for credentials in several
places on its own. None of that fits Marlin: core stays small, and wiring is generated and
readable. Most of what a backend needs from Firebase is small, though:
- an ID token is a JWT checked against keys that Google publishes;
- an App Check token is a JWT checked against a JWKS;
- an FCM message is one HTTPS request with an OAuth access token from a service account.

Marlin already verifies JWTs against a rotating JWKS (`JwtAuthenticator`, `Jwks`) and has an
HTTP client (marlin-client).

## Decision

### A battery on Firebase's REST APIs
- **marlin-firebase**, installed with `marlin add firebase`, following ADR 0060's rules:
  - it's its own module;
  - the app owns what's visible;
  - behaviour that varies sits behind providers;
  - it's configured under `marlin.firebase.*`;
  - it has a Dev UI section and a guide page;
  - `marlin remove firebase` takes it out.
- `marlin add firebase` works like every other capability:
  - it adds the dependency and `FirebaseModule` to the app's imports;
  - it writes the `marlin.firebase.*` keys into application.yml, `FIREBASE_CREDENTIALS` into
    `.env.example`, and the push tokens migration when ADR 0059's devices aren't installed;
  - when the app has Docker or Kubernetes files, it says to rerun `marlin add docker` or
    `marlin add kubernetes`.

  `marlin remove firebase` takes all of that out. Each feature (authentication, App Check, push)
  is on once it's used: a provider that declares `FirebaseAuthenticator`, an `@AppCheck`
  annotation, or an injected `Push`.
- No Firebase Admin SDK. Each feature calls Firebase's REST API through marlin-client, and JSON
  is read with Marlin's generated codecs.
- **Configuration:**
  - `marlin.firebase.project-id` is required.
  - `marlin.firebase.project-number` is needed for App Check.
  - Credentials, needed only for features that call Google (FCM, custom tokens, user
    management):
    - on Google Cloud, the metadata server's token;
    - elsewhere, a service account key read through marlin-secrets or `FIREBASE_CREDENTIALS`.
  - The key is never written into a file `marlin add` creates. `.env.example` and the
    Kubernetes secrets name the variable only.
- Verifying ID tokens and App Check tokens needs no credentials, only the project id and number.

### Authentication
- `FirebaseAuthenticator` signs callers in from `Authorization: Bearer <Firebase ID token>`. It
  checks:
  - RS256, with Google's securetoken keys, cached and rotated through `Jwks`;
  - `iss` is `https://securetoken.google.com/<project-id>`, and `aud` is the project id;
  - `exp`, plus `iat` and `auth_time` not in the future;
  - a non-empty `sub`.
- The caller's id is the Firebase `uid`. Email, `email_verified` and the sign-in provider are
  available to the app. Roles and permissions come from custom claims, with claim names in
  configuration, as with `JwtAuthenticator`.
- **Options:**
  - `check-revoked`: also asks Firebase whether the user is disabled or their tokens were
    revoked, cached for a short time;
  - session cookies, for server-rendered apps: `iss` `https://session.firebase.google.com/<id>`,
    with their own keys;
  - linking to marlin-accounts: on first sign-in, an `Account` is found or created for the
    `uid`, so the rest of the app works with accounts as usual.
- **The Firebase Auth emulator.** When `FIREBASE_AUTH_EMULATOR_HOST` is set, its unsigned
  tokens are accepted, in the dev and test profiles only. Otherwise the app refuses to start and
  the message names the variable.
- `marlin-testing` gets a fake that issues ID tokens signed with a test key, so tests never call
  Google.

### App Check
- `@AppCheck` on a controller or route requires an `X-Firebase-AppCheck` token. The token is
  verified against App Check's JWKS, with `iss` `https://firebaseappcheck.googleapis.com/<number>`
  and `aud` `projects/<number>`. A missing or invalid token gets 401 before the handler runs.
- `@AppCheck(consume = true)` uses limited-use tokens and spends each one through Firebase's
  API, so a token can't be replayed. This is for sensitive actions such as payments.
- **With ADR 0059 installed:**
  - a verified App Check token counts as app integrity: the request came from the genuine app,
    through Play Integrity, App Attest, DeviceCheck or reCAPTCHA;
  - a failed check is a `RiskSignal`.

  App Check doesn't say whether a device is rooted or an emulator, so those flags stay declared.

### Cloud Messaging
- `push.send(message)` sends through FCM's HTTP v1 API, to a device token, a topic or a
  condition. A message has:
  - a notification and data;
  - Android, APNs and web push overrides;
  - a TTL and a collapse key.

  Sending to many tokens runs requests in parallel within a limit, since v1 has no batch
  endpoint.
- With marlin-queue, sends go through the queue: the request doesn't wait, 429 and 5xx responses
  are retried with backoff that respects `Retry-After`, and failures are logged by message.
- **Push tokens:**
  - with ADR 0059's devices, a token is stored on the device row, and a remote sign-out
    removes it;
  - without devices, `marlin add firebase` writes a `firebase_push_tokens` table and a
    controller to register and remove tokens. The TypeScript client gets
    `registerPushToken(token)`.
  - When FCM answers that a token is unregistered or invalid, the token is deleted.
- Topics: subscribing and unsubscribing tokens, and sending to a topic.
- ADR 0060's notifications battery uses this as its push channel for FCM. APNs without
  Firebase stays a separate adapter there.

### Tokens and users for Firebase's own rules
- `firebaseAuth.customToken(uid, claims)` mints a custom token, signed with the service
  account. An app that signs users in itself can then hand them to the Firebase client SDK, for
  example so Firestore's security rules see them.
- `firebaseAuth.users()`: get a user, disable or enable them, delete them, revoke their tokens,
  and set custom claims. With marlin-access, an account's roles can be mirrored into claims
  when they change, so security rules and the backend agree.
- This is a small client for those calls, not a full admin API.

### Seen everywhere
- **The Dev UI Firebase section:** the project, which features are on, recent token
  verifications and failures with the reason, and recent pushes with FCM's answer. Tokens are
  never shown.
- `marlin config check` knows the `marlin.firebase.*` keys. `marlin doctor` warns when FCM is
  used with no credentials.

## Phases
1. Authentication (ID tokens, session cookies, the emulator, the test fake, linking to accounts)
   and App Check.
2. Cloud Messaging: the push tokens table or device link, topics, sending through the queue, and
   the notifications battery's FCM channel.
3. Custom tokens, user management and roles mirrored into claims.

After launch, next to ADR 0060's notifications battery. Phase 1 doesn't depend on notifications
and can come earlier if users ask.

## Not doing
- **Firestore or the Realtime Database as Marlin data stores.** An app has one store of each
  kind, and MongoDB is Marlin's document store. An app can still call Firestore with Google's
  client in its own code.
- **The Firebase Admin SDK** as a dependency.
- **Remote Config.** marlin-flags (ADR 0060) holds the server's flags. Syncing the two can come
  later if asked.
- **Cloud Storage for Firebase as a new adapter.** Its buckets are Cloud Storage buckets, which
  marlin-storage reaches through the S3-compatible endpoint with HMAC keys. The guide shows how.
  A native adapter comes only if that falls short.
- **Analytics, Crashlytics, Hosting and Cloud Functions.** These are client-side or deployment
  products.

## Consequences
- An app that started on Firebase moves its backend to Marlin without the Admin SDK's
  dependencies. Sign-in, push and App Check are each one `marlin add` and a few config keys.
- Marlin follows Firebase's REST APIs and token formats itself. When Google changes one, the
  module needs a release. Contract tests against recorded responses catch format changes.
- Verifying tokens works offline after the first key fetch, and needs no secrets.

## As built (phase 1, sign-in and App Check, 2026-12-31)

- **`FirebaseAuthenticator` is two `JwtAuthenticator`s**, one for ID tokens and one for session
  cookies, plus the `iat` and `auth_time` checks. Google publishes both key sets as maps of key
  ids to X.509 certificates, not as a JWKS, so `Jwks` reads that format too. A new
  `JwtAuthenticator.Builder.describedAs` names the token in 401s, such as `Invalid Firebase ID
  token: the token expired.`
- **Beside the app's own tokens.** Bearer tokens whose `iss` names another issuer are left to the
  app's other authenticators. Core changed with it: a 401 from one authenticator no longer stops
  the ones after it, since the credential may be theirs. When none signs the caller in, one 401
  joins what each found wrong. The order of providers doesn't matter.
- **App Check is a guard, not a new annotation.** `@UseGuards(AppCheck.class)` and
  `@UseGuards(LimitedUseAppCheck.class)` replace `@AppCheck` and `@AppCheck(consume = true)`, so
  neither core nor the processor knows about Firebase. `AppCheck.app(ctx)` names the app.
- **Credentials came in phase 1**, because limited-use tokens are spent through Firebase's API.
  `FirebaseCredentials` signs a JWT bearer grant with a service account key (JSON or a file path
  in `marlin.firebase.credentials`), or asks the metadata server when that's empty. Access tokens
  are reused until a minute before they expire.
- **The JDK's HTTP client, not marlin-client**, as `Jwks` already does: these are a few fixed
  calls, and marlin-client's typed clients would add nothing. Phase 2 may revisit this for FCM.
- **Linking to accounts uses marlin-oauth2's identities**, with provider `firebase` in
  `marlin_external_identities`, so a linked app needs `marlin add oauth2` for the table. As with
  OAuth2 sign-in, an email that already has an account isn't linked by the email alone: the
  answer is 409, and `firebaseAuthenticator.link(accountId, idToken)` links it for the signed-in
  owner. A user without a verified email gets 403.
- **The emulator** is `marlin.firebase.auth-emulator-host`, set from
  `FIREBASE_AUTH_EMULATOR_HOST`. Only tokens with `alg: none` skip the signature check, and their
  claims are still checked.
- **`FakeFirebase` is in marlin-firebase, not marlin-testing**, so marlin-testing doesn't depend
  on Firebase. It signs tokens with a key made for the test.
- **The Dev UI's Firebase section** shows the project, what's in use and the last 50 checks.
  Pushes come with phase 2.
- **Moved to later phases:**
  - `check-revoked`, which needs credentials and the users API, moved to phase 3.
  - `marlin doctor`'s warning about FCM without credentials comes with FCM in phase 2.
- **Not built:** ADR 0059 has no risk signals yet, so App Check results aren't a `RiskSignal`.

## As built (phase 2, Cloud Messaging, 2026-12-31)

- **`Push`** sends through FCM's HTTP v1 API, to a token, a topic, a condition, or every token an
  account registered (`sendToAccount`), on virtual threads with a limit
  (`marlin.firebase.push.concurrency`, 16). Each send returns a `PushResult`: `Sent`,
  `Unregistered` (the token was deleted) or `Failed` with FCM's code and `retryable()`.
  `UNREGISTERED`, `SENDER_ID_MISMATCH` and an `INVALID_ARGUMENT` about the registration token
  delete the token.
- **`PushMessage`** writes `ttl`, `collapseKey` and `highPriority` for Android, APNs and web push
  at once. `android`, `apns` and `webpush` merge fields in FCM's own format on top.
- **The queue.** With `queues(...)`, `queue` and `queueToAccount` add a job to `marlin.push`.
  Messages FCM couldn't take (429, 5xx, unreachable) are queued again on their own, with FCM's
  `Retry-After` as the delay when it gives one in seconds, or a wait doubling from 10 seconds, up
  to five attempts. A message FCM refuses outright fails the job (`PermanentFailure`), so it shows
  in the queue's failed list.
- **Tokens are in `marlin_push_tokens`**, not on ADR 0059's device rows: the table works without
  marlin-devices, and Firebase-only apps' account ids are uids. A token belongs to one account,
  and registering it again moves it. Not built: a remote sign-out of a device doesn't remove its
  token yet; that needs a hook in marlin-devices.
- **`marlin add firebase`** writes `PushModule`, `PushTokensController` (`POST` and
  `DELETE /me/push-tokens`), its test and the migration when the app has a database, with the
  app's `Queues` when it has `marlin add queue`. The TypeScript client gets
  `api.pushTokens.register(...)` from the controller, rather than a hand-written
  `registerPushToken`.
- **Topics** go through the Instance ID API's `batchAdd` and `batchRemove`, a thousand tokens per
  request.
- **Seen everywhere:** the Dev UI's Firebase section lists pushes with FCM's answer (a token's
  last six characters only), and `marlin doctor` warns when the app sends pushes and `.env` sets
  no `FIREBASE_CREDENTIALS`.
- **Testing:** `FakeFirebase.push()` builds a `Push` that records messages instead of calling
  Google, and answers `Unregistered` for tokens the test names.
- **Later:** ADR 0101's notifications battery uses `Push` as its FCM channel when it's built.

## As built (phase 3, custom tokens and users, 2027-01-01)

- **`FirebaseAuth`** holds the calls that act as the service account: `customToken(uid, claims)`,
  `sessionCookie(idToken, validFor)` (5 minutes to 2 weeks), and `users()`. The class name is the
  ADR's `firebaseAuth`; it's a provider `marlin add firebase` now writes into `FirebaseModule`.
- **Custom tokens on Google Cloud.** Without a key file, the IAM Credentials API's `signJwt`
  signs the token as the metadata server's service account, as the Admin SDK does with
  `signBlob`. A 403 names the Service Account Token Creator role.
- **`FirebaseUsers`** is the small client the ADR describes: `get`, `disable`, `enable`,
  `delete`, `revokeTokens`, `setClaims` and `mergeClaims`, on Identity Toolkit's REST API. Claims
  are checked before they're sent: no names Firebase sets itself, 1000 characters of JSON at
  most. With the Auth emulator, calls go to it as `Bearer owner`, and custom tokens aren't signed.
- **`check-revoked`** (`marlin.firebase.auth.check-revoked`, or `checkRevoked(users)`) refuses
  tokens and session cookies of deleted and disabled users, and those signed in before
  `revokeTokens`. Answers are remembered for a minute; changes through the app's own
  `FirebaseUsers` clear them at once, which is why the generated module passes
  `users(auth.users())` to the authenticator.
- **Roles mirrored into claims** needed a hook in marlin-access, which had none:
  `DatabaseAccessSource.Builder.onRolesChanged(RolesChanged)`, told the granted roles after each
  `grantRole` and `revokeRole`. `RoleClaims.mirror(users)` merges them into the `roles` claim
  (or `claim(name)`), keeping the user's other claims; `linkedAccounts(identities)` maps account
  ids to Firebase uids. It runs after the change and doesn't undo it when Firebase can't be
  reached: the Dev UI and the log say so, and the next change copies all the roles again.
  Inherited roles aren't copied, only granted ones.
- **`FakeFirebase.auth()`** keeps users in the test and answers the same REST calls, so the
  claim checks and error mapping run in tests too. As in Firebase, a user exists once they've
  signed in (`idToken(uid)`), and their claims are in their next ID token.
- **Docs:** push messages moved to their own page under Techniques, so the Firebase page stays
  about sign-in, App Check and users.
- **Not built:** creating and importing users, and email action links, which the client SDKs and
  the console do.
