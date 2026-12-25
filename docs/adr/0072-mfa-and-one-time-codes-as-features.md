# 0072. Second factors and one-time codes as features of their own

**Status:** accepted · **Date:** 2026-12-25 · **Amends:** [0026](0026-second-factors-and-one-time-codes.md) (F1, F5) · **Builds on:** [0015](0015-security-deny-by-default.md), [0059](0059-devices-and-risk.md)

## Context
`marlin add accounts` gives every app second factors: `MfaController`, five second-factor routes
in `AccountsController`, three more tables, and TOTP secrets that need encryption keys in every
profile. Many apps don't want a second factor yet, or sign users in through an identity provider
that has its own. They get routes, tables and a key requirement they never asked for, and have to
delete them by hand. One-time codes have the same problem the other way round: they're useful
without accounts (confirming a payment for a user who signs in with Auth0), but their database
store and table come only with accounts.

Other systems draw the line in the same place:
- ASP.NET Core Identity, Laravel Fortify and Devise keep accounts, sessions and second factors in
  one package, and the app switches each feature on.
- Spring Security and Laravel keep checking who's calling (resource server, Sanctum) apart from
  storing users (login, Fortify).

## Decision

### 1. Where each piece lives
| Piece | Module | Turned on by |
| --- | --- | --- |
| Checking callers: JWT, identity providers, API keys, cookie sessions' check | `marlin-security` | `marlin add security` |
| Accounts: register, passwords, tokens, lockout; cookie sessions for browsers | `marlin-accounts` | `marlin add accounts` |
| Second factors: authenticator apps, recovery codes, email and SMS codes, step-up | `marlin-accounts` | `marlin add mfa` |
| One-time codes: issue, verify, store | `marlin-otp` (new) | `marlin add otp` |
| Devices and risk | `marlin-devices` | `marlin add devices` |

- **Second factors stay in marlin-accounts.** They share sign-in's lockout count, challenge and
  `amr`; a module of their own would need an interface for each of those, and the two would always
  ship together. What developers see is the command: without `marlin add mfa` the app has no
  second-factor routes, tables or keys to set.
- **Sessions stay with accounts, on by default.** Sessions and tokens are the two ways a client
  stays signed in, and most products have a browser client, often next to a mobile one. Tying
  sessions to MFA would be wrong: MFA protects both kinds of sign-in, and sessions don't need it.
  The generated controller keeps saying to delete the kind your clients don't use.
- **One-time codes get their own module.** `OneTimeCodes`, `OneTimeCodeStore` and
  `InMemoryOneTimeCodeStore` move from marlin-security, and `DatabaseOneTimeCodeStore` from
  marlin-accounts, to `dev.blackmarlin.otp`, with the `marlin_one_time_codes` migration.
  marlin-accounts and marlin-oauth2 use it through marlin-accounts' dependency. marlin-security
  gets smaller.

### 2. `marlin add accounts`
- Writes `AccountsModule` (no `.secondFactors(...)`), `AccountsController` (register, token and
  session sign-in, refresh, sign-out, me, password) and its test, and a migration with accounts,
  refresh tokens, API keys and sessions.
- Apps that added accounts before keep working: an `AccountsModule` that calls
  `.secondFactors(...)` still turns second factors on.

### 3. `marlin add mfa`
- Needs accounts first, and says so, like `marlin add devices`.
- Writes `mfa/MfaModule`, which provides a `SecondFactorSetup`: the second-factor store and the
  one-time codes email and SMS codes use, both in the database, and a commented `CodeSender` to
  offer those methods. It writes `MfaController` (in the layout's controller folder) with
  `/auth/me/mfa/...`, `/auth/sign-in/second-factor`, `/auth/session/second-factor`,
  `/auth/sign-in/send-code`, `/auth/step-up` and `/auth/step-up/send-code`, and
  `MfaControllerTest`. The migration adds `marlin_second_factors` and `marlin_recovery_codes`, and
  `marlin_one_time_codes` if it isn't there yet.
- marlin-accounts' new `AccountsFeature` connects the setup to `Accounts` as the app starts, as
  marlin-devices does, so `AccountsModule` is never edited. An app whose `AccountsModule` already
  calls `.secondFactors(...)` and also provides a setup fails to start, naming the line to delete.
- `MfaController` calls `accounts.mfa()` on each request: controllers are built before features
  install, so a controller that kept the `Mfa` from its constructor would find none. Without a
  setup, `accounts.mfa()` names `marlin add mfa`.
- Routes with `@SecondFactor` aren't refused at startup in an app without second factors: a token
  from an identity provider can carry `amr: ["mfa"]`, so those routes can still be reached.
- The note names the encryption key command, which only MFA needs.

### 4. `marlin add otp`
- Needs a database (`marlin add postgres` first), not accounts.
- Writes `otp/OtpModule`, which provides `OneTimeCodes` on the database, and the
  `marlin_one_time_codes` migration if it isn't there; adds `marlin-otp` and
  `marlin.one-time-codes` settings.
- `marlin add oauth2` writes the same migration if it's missing, since its sign-in codes use it.

### 5. `marlin remove mfa` and `marlin remove otp`
Like other capabilities: unedited files are deleted, the module leaves AppModule's imports,
migrations stay. Removing MFA leaves accounts working with passwords alone.

## Consequences
- `marlin add accounts` writes about half as much, and needs no encryption keys.
- Code importing `dev.blackmarlin.security.OneTimeCodes` or
  `dev.blackmarlin.accounts.DatabaseOneTimeCodeStore` imports them from `dev.blackmarlin.otp`.
  Black Marlin isn't published yet, so no deprecated copies are kept.
- `marlin add devices` in an app without MFA writes `POST /me/devices/sign-out-others` without
  `@SecondFactor`, since no one could pass it, and `marlin add mfa` puts it back. Trusting a device
  keeps `@SecondFactor`: it only means something once there are second factors to skip.
- Devices' `step-up` setting (ask a new device for a second factor, or an emailed code) needs MFA
  with email codes; without them a new device is refused, as before when an account had none.
- ADR 0026's F1 (one-time codes in marlin-security) and F5 (the files `marlin add accounts`
  writes) are replaced by this ADR; the rest stands.
