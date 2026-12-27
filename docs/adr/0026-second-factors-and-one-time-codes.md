# 0026. Second factors and one-time codes

**Status:** Built · **Date:** 2026-12-19 · **Amended by:** [0072](0072-mfa-and-one-time-codes-as-features.md) (F1, F5)

## Context
marlin-accounts signs users in with a password (ADR 0015, S5). A leaked or reused password is
then the whole account. Apps that keep their own users need a second factor, and they need a few
things around it that each app otherwise writes again:

- an authenticator app (TOTP), with recovery codes for a lost phone;
- codes by email or SMS, for users without an authenticator app;
- routes that ask for the second factor again before something sensitive, such as changing the
  payout account, even when the caller signed in hours ago ("step-up");
- short numeric codes for other flows: confirming an email address, a phone number, a payment.

What others do:
- Spring Security has one-time-token login and leaves TOTP to libraries; step-up is custom code.
- Laravel Fortify and Devise add TOTP and recovery codes to their account systems; Django has
  `django-otp`. None of them ties the second factor to route rules.
- OIDC providers put `amr` (how the user signed in) and `auth_time` in their tokens, and RFC 9470
  defines the `insufficient_user_authentication` answer an API gives when a route needs more.

ADR 0025 encrypts columns, which TOTP secrets need: a database dump must not let someone generate
a user's codes.

## Decision

### F1. One-time codes, a general API in marlin-security
```java
OneTimeCodes.Issued issued = codes.issue("verify-email", account.id());   // issued.code(): "482913"
mailer.send(Email.to(address).subject("Your code").text("Your code is " + issued.code()));
...
codes.verify("verify-email", account.id(), submitted);   // true once; then the code is gone
```
- Six digits by default (`length`), from `SecureRandom`, valid for 10 minutes (`ttl`).
- **One live code per purpose and subject.** Issuing again replaces it, at most once every 30
  seconds (`resend-after`): sooner is a 429 saying how long to wait.
- **Five wrong tries** (`max-attempts`) end the code, so guessing six digits has 5 chances in a
  million per code.
- Stored as a salted SHA-256 hash with its expiry and tries, in an `OneTimeCodeStore`: in memory,
  or the database (`marlin_one_time_codes`, in marlin-accounts' migration). Comparison is
  constant time.
- Sending is the app's: the code comes back to the caller, who mails or texts it.

### F2. Authenticator apps and recovery codes, in marlin-accounts
- **TOTP** (RFC 6238): HMAC-SHA1, 6 digits, 30-second steps, which every authenticator app
  supports. A code from the step before or after is accepted, for clock drift. A step that
  signed in once can't sign in again, so a code read over someone's shoulder is spent.
- **Enrolling** is two calls: `startTotp(accountId)` keeps a new 20-byte secret, not yet in use,
  and returns it with its `otpauth://` URI for a QR code (the client draws it). `confirmTotp(
  accountId, code)` turns it on once the app shows a right code, and returns ten recovery codes.
- **Secrets are encrypted** with the `marlin.data.encryption` keys (ADR 0025) in
  `marlin_second_factors.totp_secret`. Enrolling without keys fails and names the command that makes one.
- **Recovery codes** are ten random codes of 10 base32 characters (`k7m2q-x9rtp`), shown once,
  stored as SHA-256 hashes, each usable once. Making new ones voids the old.
- **Turning it off** (`disableTotp`) needs a recent second factor (F4) and is audited.

### F2b. Signing in with a second factor
```java
switch (accounts.signIn(email, password)) {
    case Accounts.Tokens tokens -> ...                     // no second factor on this account
    case Accounts.SecondFactorRequired required -> ...     // challenge, methods, expiresIn
}
```
- `signIn` returns a sealed `TokenSignIn`: `Tokens` or `SecondFactorRequired`; cookie sign-in
  returns `SessionSignIn`: `SessionStarted` or `SecondFactorRequired`. Both are `SignIn`s. The
  `SecondFactorRequired` result carries a `challenge` and the `methods` the account has:
  `totp`, `recovery`, `email`, `sms`. The password was right, but nothing is issued yet.
- The challenge is signed with a key derived from `auth.jwt-secret`, valid for 5 minutes, naming
  the account and the sign-in kind. It isn't a JWT, so `JwtAuthenticator` can never take it for
  an access token. `completeSignIn(challenge, method, code)` (or `(ctx, challenge, method,
  code)` for a session) checks a TOTP, recovery or sent code and issues tokens.
- **Wrong codes count with wrong passwords** toward the lockout (`lockout-after`), so the
  challenge can't be used to guess codes.
- Tokens and sessions carry `amr` (`["pwd"]`, or `["pwd", "otp", "mfa"]` after a second factor) and
  `auth_time`, the OIDC claims, so tokens from an identity provider work with F4 too. A refresh
  keeps the sign-in's `amr` and `auth_time`, which the refresh token row now stores.

### F3. Codes by email and SMS
- `Accounts.builder(...).codeSender(sender)`, with `CodeSender.send(Account, Channel, to, code,
  validFor)`. The app sends: through `Mailer` for email, through its SMS provider for SMS. A
  method with no sender isn't offered.
- **Email** is offered to accounts that turn it on, to their account email.
- **SMS** needs a verified phone: `startSms(accountId, phone)` sends a code, `confirmSms(
  accountId, phone, code)` turns it on. The phone is encrypted like the TOTP secret.
- At sign-in, `sendCode(challenge, channel)` sends a code for the challenge (F1 rules: one live
  code, 30 seconds between sends, five tries).
- SMS codes can be intercepted (SIM swaps), which the docs say; TOTP is the default to offer.

### F4. `@SecondFactor` on routes
```java
@Post("/payout-account")
@Permission("payouts:edit")
@SecondFactor(within = "PT10M")
public void changePayoutAccount(...) { ... }
```
- Callers need `amr` to include a second factor, from a sign-in no longer ago than `within`.
  Without `within`, any second factor at sign-in will do.
- Failing it is **401** with `WWW-Authenticate: Bearer error="insufficient_user_authentication",
  max_age=600` (RFC 9470), and a problem detail that says to confirm a code at
  `POST /auth/step-up`. Roles and permissions are checked first, so a caller who could never
  call the route gets 403 instead.
- `accounts.stepUp(accountId, code)` issues new tokens in the same sign-in with a fresh
  `auth_time`; `stepUp(ctx, code)` starts a new session, as signing in does.
- It is part of the route's access rule, so it shows in `marlin-metadata.json`, the OpenAPI
  document (`x-second-factor`) and `marlin security diff`. The build rejects it on `@Public`
  routes and with a `within` that isn't an ISO duration.

### F5. Routes and files from `marlin add accounts`
- The migration gains `marlin_second_factors`, `marlin_recovery_codes` and
  `marlin_one_time_codes`, `amr` and `auth_time` on `marlin_refresh_tokens`, and `amr` on
  `marlin_sessions`.
- `AccountsController` gains `/auth/sign-in/second-factor`, `/auth/session/second-factor`,
  `/auth/sign-in/send-code`, `/auth/step-up` and `/auth/step-up/send-code`; a new
  `MfaController` serves `/auth/me/mfa/...` for setting factors up and turning them off. Like the
  rest, they are the app's to change.

## As built
- **F1.** `OneTimeCodes` in marlin-security (`marlin.one-time-codes.*`), with
  `InMemoryOneTimeCodeStore`; `DatabaseOneTimeCodeStore` is in marlin-accounts. Codes are stored
  as `<salt>:<sha-256>`, and `consume` deletes only the code it checked, so two requests with one
  code can't both pass.
- **F2.** `Totp` (RFC 6238, tested against its vectors), `SecondFactors` and
  `SecondFactorStore` (`InMemorySecondFactorStore`, `DatabaseSecondFactorStore`), and `Mfa`, from
  `accounts.mfa()`, for setting factors up. `Accounts.builder(...).secondFactors(store, codes)`
  turns them on; without it sign-in is the password alone. Recovery codes are ten codes of 10
  characters from 32 letters and digits without 0, 1, l and o, typed in any case.
- A right password no longer clears the wrong-attempt count while a second factor is pending,
  so alternating a right password with wrong codes still locks the account. A right code clears
  it. The 429 now says "wrong passwords or codes".
- `amr` is `["pwd"]` after a password, and `["pwd", "otp", "mfa"]` (`"sms"` instead of `"otp"`
  for SMS) after a second factor. `Session` gained `amr`, and sessions give `auth_time` from when
  they started; step-up starts a new session.
- **F4.** `@SecondFactor` is in marlin-annotations, and `AccessRule.withSecondFactor(...)` in core.
  The check needs `amr` to include `mfa`. `TestUser.secondFactor()` and `secondFactorAt(when)`
  sign test callers in with one, and `AccessContract` adds a "401 without a second factor" test
  for routes whose roles and permissions it can give a caller. `access.lock.json` gets
  `secondFactor` only on routes with it, and `marlin security diff` reports dropping it, or a
  longer `within`, as more open.
- The generated app's test sets up an authenticator app, signs in with a recovery code, and
  checks the step-up 401.

## Not doing
- **WebAuthn and passkeys.** They need a browser ceremony and a sizable verifier. Later, as a
  method next to TOTP behind the same `SignIn` result.
- **Making a second factor required by role.** `@SecondFactor` on the routes that matter covers
  it, and enrolment flows differ too much between apps to pick one.
- **Built-in SMS providers.** Each has its own API and pricing; the docs show one through a
  generated HTTP client (ADR 0018).
- **One-time codes in Redis.** The database store works across instances; Redis can follow
  behind the same `OneTimeCodeStore`.

## Consequences
- `Accounts.signIn` returns `TokenSignIn` rather than `Tokens`, and session sign-in returns
  `SessionSignIn` rather than `Sessions.Started`, so callers switch on it.
- Apps that added accounts before this need the new tables and columns in a migration (the
  `marlin_accounts.sql` and `marlin_sessions.sql` in marlin-accounts show them).
- Accounts that use TOTP need `marlin.data.encryption` keys in every profile but tests.
- Access tokens grow by two claims.
