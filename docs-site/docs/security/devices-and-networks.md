---
title: Devices and networks
---

# Devices and networks

Two optional features tell the app where a caller is coming from: `marlin add devices` records
the device of every sign-in, and `marlin add network` describes the network of every request.

## Devices

`marlin add devices` (after `marlin add accounts`) adds `marlin-devices`. Every sign-in records
the device it came from, so users can see where they're signed in and sign a lost phone out, and
the app can ask for more on a device the account hasn't used.

The generated TypeScript client identifies the device on its own: it makes a random key once,
keeps it in the browser's storage and sends it as `X-Device-Id` on every request. Its details
(platform, browser, OS, language, timezone, app version) go once per page load as
`X-Marlin-Device`. Other clients send a random key of 22 to 128 letters, digits, `-` or `_` per
device. The server keeps only a hash of the key.

React Native has no `localStorage` and no browser details, so give the client storage and the
native details, here from `react-native-device-info`:

```ts
import AsyncStorage from "@react-native-async-storage/async-storage";
import DeviceInfo from "react-native-device-info";
import { Platform } from "react-native";

const api = createClient({
  baseUrl,
  device: {
    storage: AsyncStorage,
    appVersion: DeviceInfo.getVersion(),
    info: async () => ({
      platform: Platform.OS,
      osVersion: DeviceInfo.getSystemVersion(),
      model: DeviceInfo.getModel(),
      manufacturer: await DeviceInfo.getManufacturer(),
      emulator: await DeviceInfo.isEmulator(),
    }),
  },
});
```

`device: false` sends neither header. The key isn't a secret and proves nothing on its own: it
tells the account's devices apart.

`marlin add devices` writes `DevicesController`, which you can edit like your own code:

| Route | What it does |
| --- | --- |
| `GET /me/devices` | The account's devices, most recently used first; the caller's has `current: true` |
| `PATCH /me/devices/{id}` | Renames one, with `{ "name": "Work laptop" }` |
| `DELETE /me/devices/{id}` | Signs it out: its refresh tokens and sessions stop working |
| `POST /me/devices/sign-out-others` | Signs out every other device; with [second factors](second-factors.md), needs a recent one |
| `POST /me/devices/current/trust` | "Remember this device"; needs a recent second factor |
| `DELETE /me/devices/{id}/trust` | Stops trusting one |

Signing in again on a signed-out device brings it back. What happens on a device the account
hasn't used is `marlin.devices.new-device`:

| Value | Sign-in on a new device |
| --- | --- |
| `allow` | Goes ahead |
| `notify` (default) | Goes ahead, and the owner gets an email when marlin-mail is added |
| `step-up` | Also asks for a second factor. Accounts without one get an emailed code when `MfaModule`'s code sender sends email; otherwise, or without `marlin add mfa`, the sign-in is refused with 403 |
| `block` | Refused with 403 |

The new-device rules skip an account's first device, so sign-up and the first sign-in go ahead
under any value. Every new device is a `device.new` audit event. A trusted device skips the second factor
at sign-in for `marlin.devices.trust-for` (30 days); a route's `@SecondFactor(within = ...)`
still asks when the last one is older than its window. Trusting needs a sign-in with a second
factor, so a stolen password can't make a device trusted. To tell owners some other way than
email, give the builder in `DevicesModule` a notice:

```java
@Provides
static Devices devices(Db db, Config config, Sms sms) {
    return Devices.builder(new DatabaseDeviceStore(db)).fromConfig(config)
        .notice((account, device, ip) -> sms.send(account, "New sign-in on " + device.name() + " from " + ip))
        .build();
}
```

Devices unseen for `marlin.devices.retention` (90 days) are deleted.

### The caller's device in business logic

Inject `DeviceContext` into a controller or provider, like any other dependency, and ask it about
the caller's device while a request is served. One instance serves every request and reads the
one being served, so a singleton can hold it:

```java
import dev.blackmarlin.core.client.DeviceContext;

@Authenticated
@Controller("/payouts")
public class PayoutsController {

    private static final BigDecimal LIMIT = new BigDecimal("500.00");

    private final PayoutService payouts;   // your own service
    private final DeviceContext device;    // provided by Black Marlin

    public PayoutsController(PayoutService payouts, DeviceContext device) {
        this.payouts = payouts;
        this.device = device;
    }

    @Post
    public Payout create(@Body NewPayout request) {
        if (device.isNew() && request.amount().compareTo(LIMIT) > 0) {
            throw new HttpStatusException(403,
                "Large payouts can't be made from a new device for a day. "
                    + "Try again tomorrow.");
        }
        return payouts.create(request);
    }
}
```

`isNew()` is true for `marlin.devices.new-for` (a day) after the account first signed in on it,
a new account's first device included.
Fields the client declares, such as `platform()` or `isEmulator()`, are for display and soft
decisions; `isEmulator()` and `isRooted()` return a `Flag` that says whether the value was
declared or attested, and nothing is attested yet. Without marlin-devices, or outside a request,
the context knows nothing and every check is false. `NetworkContext` gives the caller's address
(more with [`marlin add network`](#networks)), and `ClientContext` carries both into background
work with `snapshot()` and `restore(...)`.

## Networks

`marlin add network` adds `marlin-network`, which says what network each caller comes from, for
business logic and, later, risk checks. Inject `NetworkContext` the same way as `DeviceContext`:

```java
import dev.blackmarlin.core.client.NetworkContext;

@Injectable
public class Transfers {

    private final NetworkContext network;

    public Transfers(NetworkContext network) {
        this.network = network;
    }

    public Transfer submit(Transfer transfer) {
        boolean abroad = !network.country().equals(Optional.of("NG"));
        if (network.isTor().confirmed() || (network.isNewForAccount() && abroad)) {
            return review(transfer, "a transfer from Tor or from a new address abroad");
        }
        return send(transfer);
    }
}
```

| Value | Comes from |
| --- | --- |
| `ip()`, `version()` | The connection, after `marlin.server.trusted-proxies` |
| `asn`, `isp()` | An ASN file, such as MaxMind's GeoLite2 ASN |
| `country()`, region and city | A city or country file, such as GeoLite2 City |
| `isTor()` | The Tor Project's public exit list, downloaded once a day |
| `isVpn()`, `isProxy()`, `isHosting()` | A `NetworkIntelligence` you provide; none ships, since good lists are paid |
| `isNewForAccount()` | The account's sightings: true for `marlin.network.new-for` (a day) after its first request from the address |

The IP files are ones you download, so Marlin calls no lookup service. MaxMind's GeoLite2 files are
free with an account; DB-IP's Lite files work too. Set the paths, and keep the files out of git:

```yaml
marlin:
  network:
    asn-database: ${NETWORK_ASN_DATABASE:}    # such as /data/GeoLite2-ASN.mmdb
    city-database: ${NETWORK_CITY_DATABASE:}  # GeoLite2-City.mmdb or GeoLite2-Country.mmdb
```

Without them the context still has the address and Tor. A path with no file stops the app from
starting, with the fix in the message. Until the first download of the Tor list succeeds,
`isTor()` is unknown rather than false; a failed download keeps the last list. Generated apps turn
the download off in tests, and `marlin.network.tor.enabled: false` turns it off anywhere the
server can't reach the internet.

Every value is a `Flag` or plain value that says where it came from, so `isTor().confirmed()` is
true only when the list said so. Signed-in requests are recorded in `marlin_network_sightings`, one
row per account, device and address. Each row is written at most once per
`marlin.network.touch-every` (five minutes) in each instance, after the handler and off the
request's thread. An account's first address is never new. `Networks.sightings(accountId)` lists
them for a "where you've signed in" screen, `forget(accountId)` deletes them, and rows unseen for
`marlin.network.retention` (90 days) are deleted.

To say which addresses are VPNs or proxies, provide a `NetworkIntelligence`. It's asked at most
once per request, when something reads the network, so cache its answers:

```java
@Provides
static NetworkIntelligence intelligence(IpinfoClient ipinfo) {
    return ip -> ipinfo.privacy(ip).map(p -> new Verdict(p.vpn(), p.proxy(), p.hosting())).orElse(Verdict.UNKNOWN);
}
```

## Related pages

- [Accounts and sessions](accounts.md): the sign-ins devices are recorded for
- [MFA](second-factors.md): what `step-up` asks for on a new device
- [Mail](../techniques/mail.md): new-device emails
- [TypeScript client](../apis/typescript-client.md): the device key and details it sends
