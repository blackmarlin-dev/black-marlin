---
title: Multi-factor authentication (MFA, 2FA)
sidebar_label: MFA and 2FA
---

# Multi-factor authentication (MFA, 2FA)

`marlin add mfa` (after `marlin add accounts`) adds multi-factor authentication: a second factor,
such as a code from an authenticator app, after the password. It writes `mfa/MfaModule`, an
`MfaController` where the layout puts controllers, its test, and a migration with the
`marlin_second_factors` and `marlin_recovery_codes` tables (and `marlin_one_time_codes` if it isn't
there yet). `MfaModule` provides a `SecondFactorSetup`, which marlin-accounts connects to `Accounts`
as the app starts, so `AccountsModule` doesn't change. `MfaController` serves:

| Route | Does |
| --- | --- |
| `POST /auth/sign-in/second-factor`, `/auth/session/second-factor` | Finishes a sign-in with a second factor |
| `POST /auth/sign-in/send-code` | Sends a sign-in code by email or SMS |
| `POST /auth/step-up`, `/auth/step-up/send-code` | Confirms a second factor again, for `@SecondFactor` routes |
| `/auth/me/mfa/...` | Sets up and turns off second factors |

```bash
marlin add mfa
```

```text
Updated src/main/resources/application.yml
Created src/main/resources/db/migration/V6__marlin_mfa.sql
Created src/main/resources/db/migration/V7__marlin_one_time_codes.sql
Created src/main/java/com/example/shelf/mfa/controller/MfaController.java
...
Created src/test/java/com/example/shelf/mfa/controller/MfaControllerTest.java
Created src/main/java/com/example/shelf/mfa/MfaModule.java
Updated src/main/java/com/example/shelf/AppModule.java
Next: mfa/MfaModule and MfaController (in the layout's controller folder) add second
  factors to accounts: authenticator apps and recovery codes under /auth/me/mfa, and email
  and SMS codes once MfaModule has a CodeSender. Accounts with one get a challenge at
  sign-in, finished at /auth/sign-in/second-factor (or /auth/session/second-factor), and
  @SecondFactor(within = "PT10M") asks for a recent one on sensitive routes (POST
  /auth/step-up). TOTP secrets are encrypted: run `marlin secrets set
  marlin.encryption.keys.k1 --generate --profile dev` (and for each deployed profile).
```

Then run `marlin db sync`, and give dev an encryption key for the TOTP secrets with the command
the note names.

From then on, accounts can add a second factor, and sign-in asks for it:

| Method | Set up with | Signs in with |
| --- | --- | --- |
| `totp`, an authenticator app | `POST /auth/me/mfa/totp` returns `secret` and an `otpauth://` `uri` to show as a QR code; `POST /auth/me/mfa/totp/confirm` with the code the app shows | The app's current code |
| `email` | `POST /auth/me/mfa/email` | A code sent to the account's email |
| `sms` | `POST /auth/me/mfa/sms` with `phone` (`+447700900123`), then `/auth/me/mfa/sms/confirm` with the code sent | A code sent to the phone |
| `recovery` | Ten codes, returned when the account turns on its first factor | One of them, once each |

When a password is right and the account has a second factor, sign-in returns a challenge
instead of tokens or a session:

```json
{ "challenge": "MXxkOGU0...", "methods": ["totp", "recovery"], "expiresIn": 300 }
```

The client asks for a code and posts it, within 5 minutes:

```bash
curl -X POST localhost:6275/auth/sign-in/second-factor -H 'Content-Type: application/json' \
  -d '{"challenge": "MXxkOGU0...", "method": "totp", "code": "492039"}'
```

For `email` and `sms`, first post the challenge and method to `/auth/sign-in/send-code`. In Java,
switch on the result:

```java
// accounts is the Accounts that AccountsModule provides
switch (accounts.signIn(email, password)) {
    case Accounts.Tokens tokens -> ...
    case Accounts.SecondFactorRequired required -> ...   // required.challenge(), required.methods()
}
```

- **Authenticator apps** use TOTP (RFC 6238): 6 digits, 30-second steps, one step of clock drift
  either way. Each code signs in once.
- **The TOTP secret and the phone are encrypted** in `marlin_second_factors` with the
  [column encryption keys](../data/encrypted-columns.md). Tests get random keys; for other profiles,
  make one with `marlin secrets set marlin.encryption.keys.k1 --generate --profile dev`.
  Setting up an app without keys fails and names that command.
- **Recovery codes** look like `k7m2q-x9rtp`. They are shown once and stored as hashes.
  `POST /auth/me/mfa/recovery-codes` replaces them.
- **Wrong codes count with wrong passwords**: five in a row lock sign-in for 15 minutes. A right
  password doesn't reset the count while the code is still due, so guessing codes between
  password attempts doesn't help.
- **The challenge isn't a token.** It's signed with a key derived from `auth.jwt-secret`, names
  the account and the kind of sign-in, and is useless as an `Authorization` header.
- Access tokens and sessions carry `amr` (`["pwd"]`, or `["pwd", "otp", "mfa"]` after a second
  factor) and `auth_time`, the claims identity providers use too. A refresh keeps both.
- The name apps show next to the account is `marlin.accounts.second-factor.issuer`, or else
  `app.name`.

**Codes by email and SMS** need a `CodeSender`, which sends with your mailer or SMS provider.
Until `MfaModule` passes one, those methods aren't offered:

```java
@Provides
static SecondFactorSetup secondFactors(Db db, Config config, Mailer mailer, SmsClient sms) {
    OneTimeCodes codes = OneTimeCodes.builder(new DatabaseOneTimeCodeStore(db)).fromConfig(config).build();
    return new SecondFactorSetup(new DatabaseSecondFactorStore(db), codes, CodeSender.of(
        (account, code, validFor) -> mailer.send(Email.to(account.email()).subject("Your sign-in code")
            .text("Your code is " + code + ".")),
        (account, phone, code, validFor) -> sms.send(phone, "Your code is " + code)));
}
```

`SmsClient` here stands for your provider's API, such as a [generated HTTP client](../techniques/http-client.md).
SMS codes can be taken over with the phone number (SIM swaps), so offer an authenticator app first.

**Asking again before sensitive actions.** `@SecondFactor(within = "PT10M")` lets a route through
only when the caller's second factor is at most 10 minutes old. Others get 401:

```http
HTTP/1.1 401 Unauthorized
WWW-Authenticate: Bearer error="insufficient_user_authentication", error_description="A second factor is required", max_age=600
```

That's RFC 9470's answer, so clients can tell it from an expired token. They post a code to
`/auth/step-up` (with `method` and `code`), get new tokens (or a new session and CSRF token), and
call the route again. Without `within`, any second factor at sign-in will do. A caller without the
route's roles or permissions gets 403 first. `MfaController` itself uses it: turning a factor off
or replacing recovery codes needs a second factor in the last 10 minutes.

`@SecondFactor` reads the standard claims, so it also works with tokens from an identity
provider that puts `mfa` in `amr` after a multi-factor sign-in.

## Testing

`marlin add mfa` writes `MfaControllerTest`. For a route with `@SecondFactor`, such as a
`@Delete("/accounts/{id}")` with `@SecondFactor(within = "PT10M")`, a test user can carry a
recent second factor or an old one, without codes:

```java
var fresh = client.as(TestUser.of("ada").secondFactor());
assertEquals(204, fresh.delete("/accounts/ada").status());

var stale = client.as(TestUser.of("ada").secondFactorAt(Instant.now().minus(Duration.ofHours(1))));
assertEquals(401, stale.delete("/accounts/ada").status());
```

The [`AccessTest`](overview.md#in-tests) that `marlin new` writes checks that every
`@SecondFactor` route answers 401 to a caller without one.

## Coming from Spring Boot or NestJS

Neither has second factors built in. They're usually an identity provider's feature, such as
Auth0's or Keycloak's, or written by hand:

| Written by hand | Black Marlin |
| --- | --- |
| A TOTP library such as `otplib` or `java-totp`, a secrets table and setup routes | `marlin add mfa` |
| Recovery codes you generate and hash | Ten codes, hashed, with a route to replace them |
| A "recently confirmed" flag in the session | `@SecondFactor(within = "PT10M")`, with RFC 9470's 401 |

With an identity provider, keep its MFA: `@SecondFactor` reads the `amr` and `auth_time` claims
its tokens carry.

## When it fails

**`@SecondFactor` on a public route:**

```text
HelloController.java:20: error: GET /hello (HelloController.hello) is @Public, so nobody
  signs in and there's no second factor to ask for. Replace @Public with @Authenticated
  (or a role or permission), or remove @SecondFactor.
```

**A `within` that isn't a duration:**

```text
BookmarksController.java:39: error: @SecondFactor(within = "10 minutes") on
  BookmarksController.findOne isn't a positive ISO-8601 duration in whole seconds. Use one
  such as "PT10M" (10 minutes) or "PT1H", or leave it out for any time.
```

## Related pages

- [Accounts and sessions](accounts.md): the sign-in a second factor finishes
- [OTP](one-time-codes.md): the code machinery for your own flows
- [Encrypted columns](../data/encrypted-columns.md): the keys that encrypt TOTP secrets
- [Mail](../techniques/mail.md): sending sign-in codes by email
