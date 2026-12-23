# 0059. Devices, network, locations and risk

**Status:** accepted; phase 1 built; phases 2 and 3 after launch · **Date:** 2026-12-24 · **Builds on:** [0033](0033-typescript-client.md), [0053](0053-hashing-and-encryption-for-every-app.md)

## Context
Apps that handle money or personal data all end up building the same things:
- a list of the devices signed in to an account;
- "sign out that device" and "sign out everywhere";
- an email when someone signs in from a new device;
- a second factor asked for on an unfamiliar device but not on a trusted one;
- checks that stop an obvious attack before it reaches the business logic, such as one device
  creating 50 accounts, a sign-in through Tor, or a phone whose GPS says Abuja while its IP
  says Amsterdam.

Every team designs its own tables for devices, IP addresses and locations, decides on its own
which fields to trust, and writes its own checks, usually after the first incident. Fintech
teams then buy a fraud service, and still need the device, network and location data to feed it.

Marlin already has most of the pieces:
- marlin-accounts: accounts, refresh-token families per sign-in, cookie sessions, second factors,
  and step-up with `@SecondFactor`;
- `Audit` events and `AuditSink` providers;
- rate limits;
- the TypeScript client (ADR 0033), which every web and React Native frontend calls through;
- `marlin.encryption` for values that must not be stored in plain text.

What's missing:
- a well-structured place to keep what the app knows about devices, networks and locations;
- a client that sends the device's side of it without the frontend writing code;
- a clear line between what the server sees, which it can trust, and what the client
  declares, which it can't, unless the platform attests it;
- a customisable place to decide whether an action looks risky.

## Decision

### Three capabilities, each on its own
- `marlin add devices`, `marlin add network` and `marlin add locations`. Each writes its migration
  and installs its module, and each is useful without the others. Risk checks (below) use
  whichever are installed.
- `devices` needs accounts. `network` and `locations` work with or without accounts: without
  them, they key on the device or the IP.
- They all need a relational database. MongoDB comes later.
### Contexts for business logic
Each capability gives an injectable context for the current request, so business code decides
with typed values instead of parsing headers or querying tables:
- **`DeviceContext`** (devices): the device's id, platform, OS and app version, model, timezone,
  language, `isNew()`, `isTrusted()`, `isRevoked()`, attestation (`attested()`, `isEmulator()`,
  `isRooted()`, each saying whether it's attested or only declared), and first and last seen.
- **`NetworkContext`** (network): the IP and its version, ASN, ISP, connection type, the IP's
  country, `isTor()`, `isVpn()`, `isProxy()`, `isHosting()`, and `isNewForAccount()`.
- **`LocationContext`** (locations): the source (GPS, IP or declared), coordinates rounded as
  configured, accuracy, country, region, city, `isMock()`, `distanceKmFrom(other)`,
  `lastKnownForAccount()`, and `agreesWithNetwork()`.

```java
@Injectable
public class Transfers {
    private final DeviceContext device;
    private final NetworkContext network;
    private final LocationContext location;

    public Transfers(DeviceContext device, NetworkContext network, LocationContext location) {
        this.device = device;
        this.network = network;
        this.location = location;
    }

    public Receipt send(TransferRequest request) {
        if (request.amount().compareTo(LIMIT) > 0 && (device.isNew() || network.isVpn() || !location.agreesWithNetwork())) {
            return hold(request, "a large transfer from a new device or an unusual network");
        }
        return complete(request);
    }
}
```

- They're injected like any provider, through the constructor or as a handler parameter. Each
  is one instance that reads the request being served whenever it's called, so a singleton
  service sees each caller's values. Outside a request they report nothing known, never null.
- `ClientContext` holds all three, for code that wants them together.
- Every value says where it came from: observed by the server, looked up, attested, or declared
  by the client. Business rules can then require attested or observed values.
- A queue job or Kafka event started from a request can carry a snapshot (`ClientContext.snapshot()`),
  so later steps decide on the context of the request that caused them.
- Each context is empty when its capability isn't installed or nothing is known yet. Risk
  signals receive the same contexts.

### Who supplies what
The server never takes from the client what it can see itself. A client could send someone
else's user id, or another IP address.

| Data | Comes from | Trusted |
| --- | --- | --- |
| Account, session, time, IP address and IP version | the server: sign-in and the connection | yes |
| ASN, ISP, country, region and city for the IP | the server, from database files the app configures (such as MaxMind GeoLite2 ASN and City) | fairly |
| Tor exit node | the server, from the public Tor exit list, refreshed daily | yes |
| VPN, proxy, hosting provider | a `NetworkIntelligence` provider; none ships, since good lists are paid (IPinfo, IP2Proxy) | as good as the source |
| Device key, platform, OS version, app version, model, manufacturer, screen, timezone, language, biometrics enabled, connection type | the client | declared |
| Rooted or jailbroken, emulator, mock location | native apps only, and trusted only through **attestation** | when attested |
| GPS location and its accuracy | the client, after the user grants permission | declared |

- **Attestation.** A native app sends an Apple App Attest or Google Play Integrity token. The
  server verifies it with Apple or Google and records the verdict on the device. Without it, a
  rooted phone simply reports `false`, so unattested flags are recorded as declared, never as
  facts.
- **Mismatches are the strongest signals.** A GPS country that differs from the IP's country, a
  declared timezone that doesn't fit either, or an attested emulator are each signals.

### What's stored
Rows hold what changes rarely, so tables don't grow with traffic:
- **`marlin_devices`** (devices):
  - account, a keyed hash of the device key (never the key itself), and name (such as
    "Chrome on macOS", renameable);
  - platform, OS version, app version, model, manufacturer, screen, timezone, language, and
    biometrics enabled;
  - attestation verdict and time;
  - first seen, last seen, trusted until and revoked at.

  Each refresh-token family and cookie session records its device.
- **`marlin_network_sightings`** (network): one row per account, device and IP. It holds the IP
  version, ASN, ISP, connection type, Tor, VPN and proxy flags and the country, with first seen,
  last seen and a count.
- **`marlin_locations`** (locations): written at sign-in and on actions that ask for a location,
  not on every request. It holds the account, device, source (GPS, IP or declared), latitude,
  longitude, accuracy, country, region, city and postal code, mock location (attested or
  declared), and the time.

### The TypeScript client sends the device's side (ADR 0033)
When an app has `devices`, the generated client does this without the frontend writing code:
- It creates a random device key once and keeps it in the browser's or app's storage.
- It sends the device details once per session, and again when they change: platform and OS
  from User-Agent Client Hints, timezone and language from `Intl`, screen, and the app version
  from the client's options. Every request after that carries only `X-Device-Id`.
- React Native apps pass a `deviceInfo` provider for the native fields, such as model,
  manufacturer, biometrics and an attestation token. The guide shows how with
  `react-native-device-info`.
- **Location is never collected silently.** The app calls `api.context.shareLocation()` when it
  has asked the user. A route marked `@RiskCheck` whose policy needs a fresh location answers 428
  with a problem naming it. The generated client then calls the app's location callback and
  retries once. Without a callback, the error reaches the app.
- Native Swift and Kotlin apps send the same fields through the documented `X-Marlin-Device` and
  `X-Device-Id` headers until native SDKs exist.

### Devices
- `Devices` lists an account's devices, and renames, trusts or revokes one. Revoking a device
  revokes its refresh-token families and sessions. `signOutEverywhere(account)` revokes all of
  them except, optionally, the current one.
- `marlin add devices` writes a `DevicesController` into the app, where it can be edited:
  `GET /me/devices`, `PATCH` and `DELETE /me/devices/{id}`, and
  `POST /me/devices/sign-out-others`. The TypeScript client gets typed calls for these routes,
  as for any route.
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

### Risk
- **Signals.** A `RiskSignal` provider looks at an action with its `ClientContext` and returns a
  score from 0 to 100 and a reason. Built in, each available when its capability is installed:
  - new device, unknown device, failed attestation, attested emulator or rooted device;
  - Tor, VPN or proxy (from the configured source), or an IP on a configured block list;
  - failed sign-ins per account and per IP in a window, and accounts per device and per IP;
  - a country not seen for the account, impossible travel, and GPS that disagrees with the IP's
    country.

  An app adds its own signals as ordinary providers, such as `LargeTransferSignal implements
  RiskSignal`.
- **Policy, in configuration.** Each signal can be turned on or off and given a weight
  (`marlin.risk.signals.<name>.*`). Each action gets thresholds and, optionally, a fresh-location
  requirement:
  ```yaml
  marlin:
    risk:
      actions:
        sign-in:      { step-up: 40, deny: 80 }
        payment.send: { step-up: 30, review: 60, deny: 90, location: required }
  ```
  The decision is `allow`, `step-up` (the `@SecondFactor` flow), `review` (the action goes
  ahead, and the event is queued for a person) or `deny`, which answers 403 with a problem that
  names no signal.
- **Where it runs:**
  - sign-in, sign-up and refresh are checked when risk is on;
  - routes opt in with `@RiskCheck("payment.send")`, which the processor turns into a generated
    interceptor, without reflection;
  - other code calls `risk.assess("payment.send", details)`.
- **Record.** Each decision above `allow` goes to `marlin_risk_events`: the time, account,
  device, IP, action, total score, each signal's score and reason, the decision, and what
  happened next. `RiskEvents` lists and resolves them, so a review screen is a few routes. Every
  decision is also an `Audit` event.
- **Dev UI.** Sections for devices, network sightings and recent risk decisions. In dev, the
  header `X-Marlin-Risk-Test: <signal>=<score>` forces a signal's score, to try the step-up and
  deny paths. Production ignores it.

### Privacy
- **Coordinates are rounded** to about 1 km by default. `marlin.locations.precision: exact`
  keeps them as sent, for apps that need it and say so in their privacy policy.
- **Retention.** `marlin.devices.retention`, `marlin.network.retention` and
  `marlin.locations.retention` (90 days by default) delete old rows. Deleting an account deletes
  its devices, sightings, locations and risk events.
- **Fingerprinting is off by default.** `marlin.devices.fingerprint: true` stores a hash of the
  declared device fields, as a "looks like the same device" signal. Hidden canvas, font or audio
  fingerprinting is never done: it's unreliable and, in many places, needs consent.
- The database files for IP lookups are files the app configures. Marlin downloads only the
  public Tor exit list, and calls no location service.

## Phases
1. **Before launch: devices and network.**
   - `marlin add devices`: the table, devices on sessions and refresh families, `Devices` and the
     generated controller, new-device `notify`, `step-up` and `block`, and trusted devices.
   - `marlin add network`: sightings, the IP database files and the Tor list.
   - `ClientContext`, the TypeScript client sending the device key and details, and the Dev UI
     sections.
2. `marlin add locations` (IP-based and GPS, with the 428 flow), and risk: signals, the policy,
   `@RiskCheck`, `risk.assess` and `marlin_risk_events`.
3. Attestation (App Attest, Play Integrity), `NetworkIntelligence` adapters for paid VPN and
   proxy sources, and native Swift and Kotlin SDKs.

## Phase 1 as built: devices
- **The key is hashed with SHA-256, not a keyed hash.** The key is 128 random bits from the
  client, so a plain hash can't be reversed by guessing, and no app secret is needed to look a
  device up. It's the same hashing as API keys (`ApiKeys.hash`).
- **Headers.** `X-Device-Id` carries the key (22 to 128 of `A-Z a-z 0-9 - _`); anything else
  counts as no key. `X-Marlin-Device` carries the details as base64url JSON, sent once per page
  load rather than once per session, because a page load is the point the client can tell. The
  React Native option is `device.info`, not `deviceInfo`, beside `device.storage`.
- **Sign-in.** marlin-accounts gained a `SignInDevices` hook, which marlin-devices fills through
  its `Feature`. Before a sign-in it answers: as usual, skip the second factor (a trusted
  device), ask for one (`step-up`), or refuse (`block`). After it, the device is recorded and
  linked to the refresh family or session, which is how signing a device out ends them
  (`Accounts.endSignIn`, `Sessions.end`).
- **The new-device rules skip an account's first device,** so sign-up isn't stepped up, blocked
  or emailed. `DeviceContext.isNew()` is still true on it for `new-for`: a brand-new account on a
  brand-new device is new. `NetworkContext.isNewForAccount()` differs on purpose: an address is
  new only against the account's other addresses, so the first one isn't.
- **Step-up without a second factor.** Accounts that have none are asked for an emailed code
  when the app's code sender sends email; the challenge records that only email counts. Without
  one, the sign-in is refused with a 403 naming the fix, rather than letting the new device in.
- **Trusting needs a second factor** in the current sign-in (`amr` has `mfa`), so a stolen
  password can't make a device trusted.
- **`isNew()`** stays true for `marlin.devices.new-for` (a day) after the first sign-in on a
  device, so checks later in that session still see it.
- **Old devices** are deleted on sign-in, at most once a day, after `marlin.devices.retention`
  (90 days) unseen; there's no separate job.
- `signOutEverywhere` became `signOutOthers`, which keeps the current device. The connection
  type isn't collected yet.

## Phase 1 as built: network
- **Marlin reads the IP files itself.** `IpDatabase` reads MaxMind's format (record sizes 24, 28
  and 32, IPv4 and IPv6 trees, pointers) from a memory-mapped file, in one class, rather than
  adding MaxMind's library and its JSON dependency. Tests build their own small files, so
  nothing is downloaded. DB-IP's Lite files use the same format and fields.
- **No foreign key to accounts.** `account_id` is the signed-in caller's subject, so network works
  with marlin-accounts or with any token provider's `sub`, as the ADR intends. `forget(accountId)`
  deletes an account's rows.
- **When rows are written.** After each handler, for signed-in callers, at most once per
  `touch-every` (five minutes) for each account, device and address in each instance, on a
  virtual thread. The request in between costs a look in a bounded map in memory. The sign-in
  request itself has no caller yet, so an address is first recorded on the next request.
- **`isNewForAccount()`** stays true for `new-for` (a day) after the first sighting of the address,
  and an account's first address is never new, as with devices.
- **Tor.** Downloaded once the app listens and every `refresh-every` (a day, at least ten
  minutes), with an 8 MB cap. A failure keeps the last list, logs once, and retries within the
  hour. Before the first success `isTor()` is unknown, never false.
- **Not stored yet:** the connection type, which the client would declare.
- **Devices' last seen.** Step 1 only moved `lastSeen` when something read `DeviceContext`.
  marlin-devices now does the same after-handler touch, once per `marlin.devices.touch-every`.
- **Dev UI.** Devices and Networks sections, each from a dev-only route its module serves
  (`/_marlin/api/devices`, `/_marlin/api/network`) and hidden without it: the latest 50 devices or
  sightings of every account, with the settings and sources. Read-only; no key hashes.

## Not doing
- Machine-learned scoring. Weights and thresholds are configuration a team can read and audit.
- Hidden browser fingerprinting.
- Trusting client-declared root, emulator or mock-location flags without attestation.
- Adapters for particular fraud services at launch. A `RiskSignal` can call one.

## Consequences
- An app gets device lists, remote sign-out, new-device emails, trusted devices, IP intelligence
  and locations from three `marlin add` commands, with the tables, migrations and client code
  written for it.
- Risk checks become configuration plus small `RiskSignal` classes, and every decision is
  recorded with its reasons.
- marlin-accounts gains a device on each refresh family and session. Apps without devices keep
  an empty column.
- Passkeys (on the roadmap) will register against a device. Their allowed origins must include
  Android apps' `android:apk-key-hash:<hash>` origins, checked as exactly as web origins.
