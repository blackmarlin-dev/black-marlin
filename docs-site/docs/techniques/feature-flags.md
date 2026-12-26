---
title: Feature flags
---

# Feature flags

marlin-flags turns features on for some callers and off for others: a role, a tenant, named
accounts, or a percentage of accounts. You don't need a deploy to change who gets a feature.

```bash
marlin add postgres security   # if the app doesn't have them yet
marlin add flags
```

`marlin add flags` adds the dependency and writes these files:

- the `marlin_flags` migration;
- `flags/FlagsModule`, which provides `Flags`;
- `FlagsController` and its test, in the layout's controller folder.

## Asking about a flag

Inject `Flags` and ask whether a flag is on for the current caller:

```java
@Injectable
public class Pricing {

    private final Flags flags;
    private final Checkout checkout;          // today's pricing
    private final NewCheckout newCheckout;    // the pricing behind the flag

    public Pricing(Flags flags, Checkout checkout, NewCheckout newCheckout) {
        this.flags = flags;
        this.checkout = checkout;
        this.newCheckout = newCheckout;
    }

    public Price price(Cart cart) {
        if (flags.on("new-checkout")) {
            return newCheckout.price(cart);
        }
        return checkout.price(cart);
    }
}
```

A flag is decided once per request. If you ask again during the same request, you get the same
answer, even if someone changes the flag meanwhile. The change applies from the next request. A
flag nobody has set is off.

Outside a request, such as in a job working for an account, name who the flag is decided for:

```java
flags.on("new-checkout", Caller.account(order.customerId()))
```

## Flagged routes

`@Flag` on a route or controller makes the route answer `404` while the flag is off for the
caller, as if the route weren't there:

```java
@Post("/checkout/v2")
@Flag("new-checkout")
public Receipt checkout(@Body Cart cart) { ... }
```

The build checks the flag's name.

As the app starts, it logs a warning for each route that names a flag nobody has set, since those
routes answer `404` to everyone. The Dev UI lists them too.

## Who a flag is on for

Flags under `marlin.flags` in configuration are fixed for the deployment:

```yaml
marlin:
  flags:
    dark-mode: true          # on for everyone
    new-checkout:
      roles: [beta]          # on for callers with the beta role,
      tenants: [acme]        # for everyone in the acme tenant,
      accounts: [user-42]    # for these accounts,
      percentage: 10         # and for 10% of the other accounts
    pricing-v2:
      everyone: true
      enabled: false         # off for everyone, whatever else it says
    internal-reports:
      everyone: true
      client: false          # left out of the client's list
```

A flag is on for a caller if any of its rules matches. `enabled: false` turns it off for everyone,
which makes it a quick kill switch.

A percentage picks accounts by a stable hash of the flag and the account:

- the same account is always in or always out, so it doesn't switch between requests;
- raising the percentage keeps every account that was already in;
- callers who aren't signed in aren't part of a percentage.

Tenant rules need the current tenant. With tenancy, add `.tenant(tenants::current)` to the builder
in `FlagsModule`.

## Changing flags at runtime

Flags in the `marlin_flags` table can change while the app runs. `FlagsController` serves them to
admins; change `@Roles` to whoever manages flags in your app:

| Route | Does |
| --- | --- |
| `GET /flags` | The caller's flags, on or off, and never the rules. In the TypeScript client, it's `api.flags.current()`. |
| `GET /flags/rules` | Every flag's rule, and whether it comes from configuration or the database. |
| `PUT /flags/{name}` | Adds or changes a database flag. Fields you leave out keep their values. |
| `DELETE /flags/{name}` | Deletes a database flag, which turns it off. |

In code, the same changes are `flags.set(name, change)` and `flags.remove(name)`.

- A flag set in configuration can't be changed this way. Change it in the configuration, or
  remove it from there to manage it at runtime.
- Every change is recorded as an `Audit` event, with who made it.
- Other instances pick up a change within 10 seconds.

In dev, the Dev UI's Flags section lists every flag. For database flags, it has buttons to turn
them on for everyone or off.

## In the frontend

```ts
const flags = await api.flags.current();   // { "dark-mode": true, "new-checkout": false }
if (flags["new-checkout"]) showNewCheckout();
```

The answer is decided for the signed-in caller and holds only names and on or off, never the
rules. Flags with `client: false` aren't in the list.

## Testing

Set flags for tests in `application-test.yml`, or add them in a test with `flags.set(...)`. Sign
test callers in with the roles a flag names:

```java
var beta = client.as(TestUser.of("ada").roles("beta"));
assertEquals(200, beta.get("/checkout/v2").status());
```
