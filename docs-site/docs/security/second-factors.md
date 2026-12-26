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
