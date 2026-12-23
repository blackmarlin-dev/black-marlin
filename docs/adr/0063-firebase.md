# 0063. Firebase

**Status:** proposed, after launch · **Date:** 2026-12-24 · **Builds on:** [0059](0059-devices-and-risk.md), [0060](0060-batteries.md)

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
