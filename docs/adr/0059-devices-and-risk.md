# 0059. Devices and risk

**Status:** proposed, before launch · **Date:** 2026-12-24 · **Builds on:** [0033](0033-typescript-client.md), [0053](0053-hashing-and-encryption-for-every-app.md)

## Context
Apps that handle money or personal data all end up building the same things:
- a list of the devices signed in to an account;
- "sign out that device" and "sign out everywhere";
- an email when someone signs in from a new device;
- a second factor asked for on an unfamiliar device but not on a trusted one;
- some way to stop an obvious attack before it reaches the business logic, such as one device
  creating 50 accounts or a sign-in from another continent ten minutes after the last one.

Every team writes its own tables, migrations and checks for these, usually after the first
incident. Fintech teams then buy a fraud service, and still need the device and session data to
feed it.

Marlin already has most of the pieces:
- marlin-accounts: accounts, refresh-token families per sign-in, cookie sessions, second factors,
  and step-up with `@SecondFactor`;
- `Audit` events and `AuditSink` providers;
- rate limits;
- the TypeScript client every frontend calls through;
- `marlin.encryption` for values that must not be stored in plain text.

What's missing is a device behind each sign-in, and a place to decide whether an action looks
risky. The checks must be customisable, since every business's idea of risk is different.

## Decision

### Devices (marlin-devices)
- `marlin add devices` needs accounts and a relational database. It writes the migration and
  installs the module.
- **Device identity.** The TypeScript client creates a random device key once, keeps it in the
  browser's or app's storage and sends it as `X-Device-Id`. Mobile and other clients send the
  same header. The server stores only a keyed hash of the key, never the key itself. Without the
  header, the device is "unknown". No fingerprinting: no canvas, fonts or other hidden signals.
  A device is what the client declares, plus what each request already shows (user agent, IP).
- **Tables:**
  - `marlin_devices`: id, account, key hash, name (such as "Chrome on macOS", renameable),
    platform, first seen, last seen, last IP, trusted until, revoked at;
  - each refresh-token family and cookie session records its device.
- **Managing devices:**
  - `Devices` lists an account's devices, and renames, trusts or revokes one;
  - revoking a device revokes its refresh-token families and sessions;
  - `signOutEverywhere(account)` revokes all of them except, optionally, the current one;
  - `marlin add devices` writes a `DevicesController` (`GET /me/devices`, `PATCH`,
    `DELETE /me/devices/{id}`, `POST /me/devices/sign-out-others`) into the app, where it can be
    edited;
  - the TypeScript client gets typed calls for these routes, as for any route.
- **New devices.** `marlin.devices.new-device` is one of:
  - `allow`;
  - `notify` (the default): an email through marlin-mail when it's installed, otherwise an
    `Audit` event;
  - `step-up`: the sign-in needs a second factor on a device not seen before;
  - `block`.
- **Trusted devices.** After a second factor, "remember this device" trusts it for
  `marlin.devices.trust-for` (30 days by default). Signing in on that device then skips the
  second factor. A route's `@SecondFactor(within = ...)` still asks when the last second factor
  is older than its window, because a trusted device isn't a fresh proof.
- **Dev UI.** A Devices section shows the signed-in accounts' devices in dev.

### Risk (in marlin-devices)
- **Signals.** A `RiskSignal` provider looks at an action and returns a score from 0 to 100 and
  a reason. Built in:
  - new device;
  - unknown device;
  - failed sign-ins per account and per IP in a window;
  - accounts created or signed in per device and per IP in a window;
  - a country not seen for the account, when an IP-to-country database is configured;
  - impossible travel, with that database;
  - IPs and networks on a configured block list.

  An app adds its own signals as ordinary providers, such as `LargeTransferSignal implements
  RiskSignal`, and the processor wires them like any other.
- **Policy, in configuration.** Each signal can be turned on or off and given a weight
  (`marlin.risk.signals.<name>.*`). Each action gets thresholds:
  ```yaml
  marlin:
    risk:
      actions:
        sign-in:      { step-up: 40, deny: 80 }
        payment.send: { step-up: 30, review: 60, deny: 90 }
  ```
  The decision is `allow`, `step-up` (the `@SecondFactor` flow), `review` (the action goes
  ahead, and the event is queued for a person to look at) or `deny`, which answers 403 with a
  problem that names no signal.
- **Where it runs:**
  - sign-in, sign-up and refresh are checked when devices and risk are on;
  - routes opt in with `@RiskCheck("payment.send")`, which the processor turns into a generated
    interceptor, without reflection;
  - other code calls `risk.assess("payment.send", details)` and gets the decision and its
    reasons.
- **Record.** Each decision above `allow` is written to `marlin_risk_events`: time, account,
  device, IP, action, total score, each signal's score and reason, decision, and what happened
  next (passed step-up, denied, reviewed by whom). `RiskEvents` lists and resolves them, so a
  review screen is a few routes. Every decision is also an `Audit` event.
- **Outside services.** A `RiskSignal` can call an outside fraud service. Marlin ships no
  service-specific adapter at launch.
- **Dev UI.** A Risk section shows recent decisions with their signals. In dev, a header
  (`X-Marlin-Risk-Test: <signal>=<score>`) forces a signal's score, to try the step-up and deny
  paths. Production ignores it.

### Privacy
- IPs and device names are personal data. `marlin.devices.retention` (90 days by default)
  deletes old device rows and risk events, and deleting an account deletes its devices and
  events.
- The IP-to-country database is a file the app configures, such as MaxMind GeoLite2. Marlin
  doesn't download it or call a location service.

## Phases
1. Devices: the table and migration, `X-Device-Id` in the TypeScript client, devices on sessions
   and refresh families, `Devices` and the generated controller, new-device `notify`, `step-up`
   and `block`, trusted devices, and the Dev UI section.
2. Risk: `RiskSignal` and the built-in velocity, device and block-list signals, the policy in
   configuration, `@RiskCheck` and `risk.assess`, `marlin_risk_events` with `RiskEvents`, and the
   Dev UI section with the dev-only test header.
3. Location: the IP-to-country file, the new-country and impossible-travel signals, and
   locations on devices.

## Not doing
- Machine-learned scoring. Weights and thresholds are configuration a team can read and audit.
- Hidden browser fingerprinting. It's unreliable and, in many places, needs consent.
- Adapters for particular fraud services at launch.
- MongoDB-backed devices at first. The tables follow marlin-accounts, which is relational.

## Consequences
- An app gets device lists, remote sign-out, new-device emails and trusted devices from
  `marlin add devices`, with the tables and migration written for it.
- Risk checks become configuration plus small `RiskSignal` classes, and every decision is
  recorded with its reasons.
- marlin-accounts gains a device on each refresh family and session. Apps without devices keep
  an empty column.
- Passkeys (on the roadmap) will register against a device. Their allowed origins must include
  Android apps' `android:apk-key-hash:<hash>` origins, checked as exactly as web origins.
