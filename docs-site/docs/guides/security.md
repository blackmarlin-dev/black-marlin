---
title: Security and access
---

# Security and access

Routes are **denied by default**. Every route, or its controller, says who may call it, and the
build fails for a route that says nothing:

```
error: GET /orders/export (OrdersController.export) doesn't say who may call it, and routes are
  denied by default. Add @Public, @Authenticated, @Roles(...) or @Permission(...) to the method
  or to OrdersController.
```

## Saying who may call a route

| Annotation | Who may call |
| --- | --- |
| `@Public` | Anyone, signed in or not |
| `@Authenticated` | Any signed-in caller |
| `@Roles("ADMIN")` | Signed-in callers with the role |
| `@Permission("orders:refund")` | Signed-in callers with the permission |
| `@Permission(rule = OwnsOrder.class)` | Signed-in callers the rule allows, [given the request's data](#rules-that-read-the-request) |
| `@RoleGroup("ENGINEERING")` | Signed-in callers with one of the [group's](#groups) roles |
| `@PermissionGroup("EDITOR")` | Signed-in callers with all of the group's permissions |
| `@SecondFactor(within = "PT10M")` | On top of any of the above: callers who [confirmed a second factor](#second-factors) that recently |

```java
import static dev.blackmarlin.annotations.Match.ALL;

@Controller("/orders")
@Authenticated                                    // every route below, unless it says otherwise
public class OrdersController {

    @Get
    @Public                                       // replaces the controller's rule
    public List<Order> list() { ... }

    @Get("/{id}")
    public Order get(@Param UUID id, @CurrentUser Principal caller) { ... }

    @Delete("/{id}")
    @Roles({"ADMIN", "SUPPORT"})                  // ADMIN or SUPPORT
    public void delete(@Param UUID id) { ... }

    @Post("/{id}/refund")
    @Permission(value = {"orders:read", "orders:refund"}, match = ALL)   // both
    public void refund(@Param UUID id) { ... }
}
```

- **A list means any of its names.** Add `match = ALL` to require every one.
- **`@Roles` and `@Permission` on one route** are both required.
- **A route's own annotation replaces its controller's**, so you can open one route inside an
  `@Authenticated` controller with `@Public`.
- Ask for the exact permission a route needs, such as `orders:refund`, rather than a broad role.

Callers who aren't signed in get **401** with a `WWW-Authenticate` header and a message saying how
to sign in. Signed-in callers without the role or permission get **403**: "This route needs roles
ADMIN or SUPPORT." Both are [problem details](../core/error-handling.md).

The build also catches mistakes such as `@Public` together with `@Roles`, an empty list like
`@Roles({})`, a name with stray spaces, and `@CurrentUser` on a `@Public` route, where it would
always be 401.

### Signed in by default

A route with no rule fails the build. In an app where nearly every route is for signed-in
callers, put `@Authenticated` on the root module, the one nothing imports, and it becomes the rule
for every route that doesn't say otherwise:

```java
@Authenticated                       // routes without a rule of their own: any signed-in caller
@Module(imports = {OrdersModule.class, HealthModule.class})
public class AppModule {}
```

```java
@Controller("/orders")
public class OrdersController {

    @Get
    public List<Order> list() { ... }               // signed in, from the app default

    @Get("/terms")
    @Public                                         // its own rule wins
    public String terms() { ... }
}
```

`marlin new my-api --features security --auth-default` starts an app this way, and `marlin g`
then writes controllers without an access line.

- **Only `@Authenticated` can be the default.** `@Public` on a module would open every route, and
  roles differ per feature, so both fail the build and say to put them on the controller.
- **It goes on the root module.** `@Authenticated` on a module another module imports fails the
  build and names the module to move it to.
- **It covers the root and every module it imports**, and the modules those import.
- **A rule on the controller or route still replaces it**, as it replaces a controller's.

Routes on the default say so: `marlin routes` shows `signed in (app default)`, `/openapi.json`
marks the operation with `x-marlin-access-from: app default`, and the Dev UI's routes table shows
each route's access under its handler. `marlin security diff` fails on a route that had its own
rule and now relies on the default, even when the rule was also "signed in", because that's how a
forgotten `@Roles` looks:

```
  ON DEFAULT  GET /orders  was signed in, now signed in (app default)
```

If it's intended, run `marlin security lock` and commit `access.lock.json`.

## Rules that read the request

Names say what kind of caller may call a route. Some checks also need the request: "the caller
placed this order". Write a `Rule<T>`, and name it in `@Permission(rule = ...)`:

```java
public final class OwnsOrder implements Rule<UUID> {

    private final OrdersRepository orders;

    public OwnsOrder(OrdersRepository orders) {
        this.orders = orders;
    }

    @Override
    public boolean allows(Principal caller, UUID orderId) {
        return orders.ownerOf(orderId).map(caller.subject()::equals).orElse(false);
    }
}
```

```java
@Get("/{id}")
@Permission(value = "orders:read-any", rule = OwnsOrder.class, match = ANY)   // support staff, or the owner
public Order get(@Param UUID id) { ... }

@Post("/{id}/cancel")
@Permission(value = "orders:cancel", rule = OwnsOrder.class, match = ALL)     // the permission and the owner
public void cancel(@Param UUID id) { ... }
```

The build gives the rule the route parameter of type `T`, here `id`, and fails when there is
none, or several with no `param = "id"` to choose. A rule that reads the request itself
implements `Rule<Context>`. Add the rule to the module's providers to inject what it needs; a
rule with a public no-argument constructor needs no provider.

Rules run after the parameters are bound and validated, and the generated code is plain Java:

```java
var caller = dev.blackmarlin.core.access.Principal.current(ctx).orElseThrow();
if (!(caller.hasPermission("orders:read-any")
    || ownsOrder.allows(caller, id))) {
    throw dev.blackmarlin.core.access.AccessCheck.denied("permission orders:read-any or rule OwnsOrder");
}
```

When an annotation mixes names and rules, `match` is required. "This permission or the ownership
rule" lets everyone with the permission in, so the build asks you to say `ANY` or `ALL` rather
than guess.

## Groups

A group names a set of roles or permissions once, so routes don't repeat the list. Define it on
a `static final String` constant whose value is the group's name:

```java
public final class Groups {

    @RoleGroup.Members({"BACKEND", "FRONTEND", "MOBILE"})
    public static final String ENGINEERING = "ENGINEERING";

    @PermissionGroup.Members({"posts:write", "posts:publish"})
    public static final String EDITOR = "EDITOR";

    @RoleGroup.Stored                     // members kept in the database
    public static final String ON_CALL = "ON_CALL";
}
```

```java
@Get("/deploys")
@RoleGroup(Groups.ENGINEERING)            // BACKEND, FRONTEND or MOBILE
public List<Deploy> deploys() { ... }

@Post("/posts/{id}/publish")
@PermissionGroup(Groups.EDITOR)           // posts:write and posts:publish
public void publish(@Param UUID id) { ... }
```

- **A role group is alternatives.** A caller is in it with any one of its roles.
- **A permission group is a bundle.** A caller has it with every one of its permissions.
- `@RoleGroup({...})` with several groups needs one of them; `match = ALL` needs each.
- An unknown name, or a role group used in `@PermissionGroup`, fails the build with the closest
  name. With a catalog, group members are checked against it too.
- **Stored groups** keep their members in the database, so operations staff can change them
  without a release. They need an [access source](#who-holds-what) that stores groups; an app
  with a stored group and none doesn't start.

`marlin routes` and the access map show the members: "role group ENGINEERING (BACKEND or
FRONTEND or MOBILE)", or "ON_CALL (members in database)". Prefer the exact `@Permission` on
routes, and use permission groups mainly to grant access to roles.

## A catalog of names

A typo in a role or permission makes a route nobody can call. List the names once, and the build
rejects any name that isn't in the list:

```java
@PermissionCatalog
public final class AppPermissions {
    public static final String ORDERS_READ = "orders:read";
    public static final String ORDERS_REFUND = "orders:refund";
}
```

```
error: @Permission on OrdersController.refund names "orders:refnud", which isn't in AppPermissions.
  Did you mean "orders:refund"? Fix the name, or add it to AppPermissions.
```

Routes can use the constants (`@Permission(AppPermissions.ORDERS_REFUND)`) or the plain strings.
`@RoleCatalog` does the same for roles. Without a catalog, any name is accepted. The catalog is
also written to `marlin-metadata.json`.

## Who holds what

Routes say what they require, in code. Who holds each role and permission comes from an
`AccessSource`. Without one, it's whatever the authenticator read, usually the token's claims.

`marlin add access` (after `marlin add postgres`) keeps roles and permissions in the database
instead. It adds `marlin-access`, a migration with the `marlin_*` tables, and an
`access/AccessModule` that provides `DatabaseAccessSource`. A caller then holds:

- the token's roles, plus the roles granted to their subject (the token's `sub`);
- every role those inherit (`ADMIN` inherits `SUPPORT`);
- the token's permissions, plus the permissions of all those roles, granted directly or
  through permission groups.

Grant access with `AccessAdmin`, which the module exports, or with SQL in a migration:

```java
admin.grantRole("user-42", "SUPPORT");
admin.grantPermission("SUPPORT", "orders:refund");
admin.inherit("ADMIN", "SUPPORT");
admin.grantPermissionGroup("WRITER", "EDITOR");
admin.addToRoleGroup("ON_CALL", "SRE");        // stored groups only
```

At startup the names the code uses (in routes, catalogs and groups) are inserted into
`marlin_roles`, `marlin_permissions` and `marlin_groups`, so an admin screen can list them. Each
caller's access is cached for `marlin.access.cache-ttl` (30 seconds by default). `AccessAdmin`
clears the cache at once on the instance it runs on, and on every other instance when the app
has [Redis](redis.md); without it, other instances pick up changes when their cache expires.

To ask another system, such as a company directory, implement `AccessSource` and provide it.
An app has at most one.

## Seeing who may call what

`marlin routes` shows every route's access:

```
METHOD  PATH                 ACCESS                                     HANDLER
GET     /orders              PUBLIC                                     OrdersController.list
GET     /orders/{id}         signed in                                  OrdersController.get
DELETE  /orders/{id}         roles ADMIN or SUPPORT                     OrdersController.delete
POST    /orders/{id}/refund  permissions orders:read and orders:refund  OrdersController.refund
```

The same summary is in `marlin-metadata.json` and in `/openapi.json`, where protected operations
list their security scheme and their 401 and 403 responses. The Swagger UI at `/docs` has an
**Authorize** button with one input per authenticator: a bearer token for `JwtAuthenticator`, and
a key for an authenticator that declares an API key scheme.

## Catching routes that open up

`marlin security lock` records who may call each route in `access.lock.json`. Commit it.
`marlin security diff` compares the compiled app with that file, or with the file on a branch
using `--against main`, and exits with status 1 when a route has become more open:

```
Access changes against access.lock.json on main:
  MORE OPEN   DELETE /orders/{id}  was roles ADMIN or SUPPORT, now signed in
  NEW PUBLIC  GET /reports         PUBLIC
  TIGHTER     GET /orders          was signed in, now role USER
  NEW         POST /orders         signed in
2 routes are more open. If that's intended, run `marlin security lock` and commit access.lock.json.
```

"More open" means some caller could call the route now but couldn't before: it became public,
lost a requirement, gained a name in an ANY list, lost one from an ALL list, or a permission can
now stand in for a rule. New protected routes, tighter rules and removed routes are listed but
don't fail. Run it in CI after the build:

```bash
./gradlew build
marlin security diff --against origin/main
```

## Signing callers in

An `Authenticator` provider recognises callers. `marlin add security` adds `marlin-security`
and an `auth/AuthModule` that provides a `JwtAuthenticator` from config:

```java
@Provides
static JwtAuthenticator jwt(Config config) {
    return JwtAuthenticator.builder().fromConfig(config, "auth").build();
}
```

It reads `Authorization: Bearer <jwt>`. Set one key source:

| Config | Tokens from |
| --- | --- |
| `auth.issuer-uri` and `auth.audience` | An OIDC identity provider (Auth0, Keycloak, Entra ID, Cognito, Okta) |
| `auth.jwks-uri` and `auth.audience` | Any issuer that publishes a JWKS |
| `auth.public-key` and `auth.audience` | One RSA or EC key, in PEM |
| `auth.jwt-secret` | HS256 tokens the app signs itself (32 characters or more) |

With `issuer-uri`, Marlin reads `<issuer>/.well-known/openid-configuration`, checks that it
names the same issuer, and fetches the keys it points to. Keys are cached and fetched again
every 10 minutes, or sooner when a token names a key id the cache doesn't have, so the provider
can rotate keys at any time. If the provider can't be reached, the keys already fetched keep
working; with none yet, requests get 503 rather than a misleading 401, and Marlin retries at
most every 30 seconds.

Tokens are rejected, with the reason, when they are:

- signed with an algorithm the key can't make. RS256/384/512 and ES256/384/512 are accepted
  with public keys and only HS256 with a secret, so a token can't turn the public key into an
  HMAC secret. `none` is never accepted.
- badly signed, expired, not yet valid (`nbf`), from another issuer, without `sub`, or for
  another API. A provider's tokens must name this API in `aud`: the app doesn't start with a
  provider and no `audience(...)`, unless you call `anyAudience()` for a provider that issues
  tokens for this API only.

Tokens must have `exp`; `allowTokensWithoutExpiry()` turns that off for tokens you can revoke
another way. Roles come from the `roles` claim and permissions from `permissions`, each a JSON
list or a space-separated string. Change them with `rolesClaim(...)` and
`permissionsClaim(...)`, for example `permissionsClaim("scope")` for OAuth scopes.

### API keys

For services calling the API, `ApiKeyAuthenticator` reads `X-Api-Key` (or another header) and
looks the key up by its SHA-256 hash, so the app never stores a usable key:

```java
@Provides
static ApiKeyAuthenticator apiKeys(Config config) {
    return ApiKeyAuthenticator.builder()
        .key(config.require("auth.billing-key-hash"), Principal.of("billing-service", "SERVICE"))
        .build();
}
```

Make a key and its hash with `ApiKeys.generate("sk_live_")`, or in a shell:

```bash
KEY=$(openssl rand -hex 32)
echo "sha256:$(printf %s "$KEY" | shasum -a 256 | cut -d' ' -f1)"
```

Give the key to the caller once and keep only the hash. Keys can expire (`new ApiKey(hash,
principal, expiresAt)`), and `store(...)` looks up keys issued at runtime: `IssuedApiKeys`
from marlin-accounts keeps them in a table (see [Accounts and passwords](#accounts-and-passwords)).
Passing a key where a hash is expected fails at startup.

### Your own authenticator

Implement `Authenticator` and add it to a module's providers. Return empty when the request has
no credential of your kind, so other authenticators can try; throw a 401 when it has one that's
wrong:

```java
@Injectable
public class DeviceAuthenticator implements Authenticator {

    @Override
    public Optional<Principal> authenticate(Context ctx) {
        Optional<String> token = ctx.header("X-Device-Token");
        if (token.isEmpty()) {
            return Optional.empty();
        }
        Device device = devices.find(token.get())
            .orElseThrow(() -> HttpStatusException.unauthorized("Unknown X-Device-Token."));
        return Optional.of(Principal.of(device.id(), "DEVICE"));
    }

    @Override
    public String hint() {
        return "send an X-Device-Token header";   // shown in 401 messages
    }
}
```

With several authenticators, the first that recognises the caller wins. If an app has protected
routes but no authenticator, it doesn't start, and the error says which route needs one.

## Accounts and passwords

When the app keeps its own users instead of using an identity provider, `marlin add accounts`
(after `marlin add postgres` and `marlin add security`) adds `marlin-accounts`, a migration with
the `marlin_accounts`, `marlin_refresh_tokens`, `marlin_api_keys` and `marlin_sessions` tables,
and an `AccountsModule` in `accounts/` with an `AccountsController` where the project's
[layout](cli.md#project-layouts) puts controllers (`accounts/controller/` in the default layer layout):

| Route | Does |
| --- | --- |
| `POST /auth/register` | Creates an account from `email` and `password`; 409 when the email is taken |
| `POST /auth/sign-in` | Returns `accessToken`, `refreshToken`, `tokenType` and `expiresIn` |
| `POST /auth/refresh` | Swaps a refresh token for a new pair |
| `POST /auth/sign-out` | Revokes the refresh token's sign-in |
| `POST /auth/session` | Signs a browser in with a session cookie; returns `csrfToken` and `expiresAt` |
| `GET /auth/session` | The session's `csrfToken` again, such as after a page reload |
| `DELETE /auth/session` | Ends the session and deletes the cookie |
| `GET /auth/me` | The signed-in account |
| `POST /auth/me/password` | Changes the password and signs out every device and session |

Mobile apps and services use the tokens; browsers are better off with the session, because
JavaScript never sees the cookie. Delete the routes your clients don't use.
[Second factors](#second-factors) come with `marlin add mfa`, and
[one-time codes](#one-time-codes) for your own flows with `marlin add otp`.

The controller is yours to change; the rules are in `Accounts`:

- **Passwords** are hashed with Argon2id, at OWASP's minimum by default (19 MiB, 2
  iterations). Raise it with `marlin.accounts.argon2.memory-kib` and `.iterations`; existing
  hashes are upgraded the next time each user signs in. Passwords need 8 to 256 characters
  (`marlin.accounts.min-password-length`), and emails are trimmed and lower-cased.
- **Sign-in** answers `401 Wrong email or password.` whether the email is unknown or the
  password is wrong, and takes about as long either way, so it doesn't reveal who has an
  account. After 5 wrong passwords in a row (`lockout-after`) sign-in answers 429 for 15
  minutes (`lockout-for`).
- **Access tokens** are HS256 JWTs signed with `auth.jwt-secret`, so the `JwtAuthenticator` from
  `marlin add security` accepts them. They carry `sub` (the account id), `email` and `roles`,
  and last 15 minutes (`access-token-ttl`, an hour at most), because a JWT can't be revoked
  before it expires.
- **Refresh tokens** are random, stored as SHA-256 hashes and last 30 days
  (`refresh-token-ttl`). Each refresh replaces the token. If a replaced token is presented
  again, someone has a copy, so every token from that sign-in is revoked and both the thief and
  the user must sign in again. Other devices stay signed in.

```java
accounts.setRoles(accountId, Set.of("ADMIN"));     // in the next access token
accounts.setDisabled(accountId, true);             // can't sign in; refresh tokens revoked
accounts.signOutEverywhere(accountId);
```

Roles on the account go into its tokens. To manage roles and permissions in the database
instead, use `marlin add access`: the account id is the subject `AccessAdmin` grants to.

**Issued API keys.** `AccountsModule` also provides `IssuedApiKeys` and an
`ApiKeyAuthenticator` that reads them, so services can call with `X-Api-Key`:

```java
@Post("/api-keys")
@Roles("ADMIN")
@Status(201)
public Map<String, String> issue(@Body IssueKey request) {
    IssuedApiKeys.Issued issued = keys.issue(request.name(),
        new Principal("service:" + request.service(), Set.of("SERVICE"), Set.of(), Map.of()), null);
    return Map.of("id", issued.id(), "key", issued.key());      // shown once; only the hash is kept
}
```

`keys.revoke(id)` stops a key at once, and `keys.issuedTo(subject)` lists a subject's keys
without the keys themselves. Keys start with `mk_` so secret scanners can spot leaked ones.

### Cookie sessions for browsers

`Sessions` (marlin-security) keeps a session per sign-in and is also an authenticator: requests
with the session cookie are signed in. `AccountsModule` provides one on the database, and
`accounts.signIn(ctx, email, password)` checks the password and starts it.

- **The cookie** is `__Host-session`: `Secure`, `HttpOnly`, `SameSite=Lax`, `Path=/`, no
  `Domain`, and gone when the browser closes. It holds 32 random bytes; the table keeps only
  their SHA-256 hash. Signing in again replaces it, so a cookie planted before sign-in is worthless.
- **Timeouts**: a session ends 30 minutes after the last request (`marlin.sessions.idle-timeout`)
  and 12 hours after sign-in however active (`absolute-timeout`). Signing out everywhere, a
  password change and disabling the account end every session of the account.
- **CSRF**: requests that change things (anything but GET, HEAD and OPTIONS) and are signed in
  by the cookie must send the session's token in `X-CSRF-Token`, or get 403. Server-rendered
  HTML forms send it in a hidden `_csrf` field instead: [rendered views](templates.md#forms-and-csrf)
  get it as `csrfToken`. Pages on other sites can make the browser send the cookie, but they
  can't read the token. JSON bodies must
  also come with `Content-Type: application/json` (415 otherwise), which HTML forms can't send.
  `@Public` routes don't look at the cookie, so they need no token.
- Requests with an `Authorization` header aren't signed in by the cookie, so the same browser
  can also call with a token.

In the browser:

```js
const res = await fetch("/auth/session", {
  method: "POST",
  headers: { "Content-Type": "application/json" },
  body: JSON.stringify({ email, password }),
});
const { csrfToken } = await res.json();          // keep it in memory

await fetch("/orders", {
  method: "POST",
  headers: { "Content-Type": "application/json", "X-CSRF-Token": csrfToken },
  body: JSON.stringify(order),
});
```

A frontend on another origin also needs `credentials: "include"` and CORS with credentials
(below). On another *site*, not just another subdomain, the cookie needs
`marlin.sessions.same-site: none` too. Sessions in one instance's memory are
`InMemorySessionStore`; `RedisSessionStore` keeps them in [Redis](redis.md).

### Second factors

`marlin add mfa` (after `marlin add accounts`) adds second factors. It writes `mfa/MfaModule`, an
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
switch (accounts.signIn(email, password)) {
    case Accounts.Tokens tokens -> ...
    case Accounts.SecondFactorRequired required -> ...   // required.challenge(), required.methods()
}
```

- **Authenticator apps** use TOTP (RFC 6238): 6 digits, 30-second steps, one step of clock drift
  either way. Each code signs in once.
- **The TOTP secret and the phone are encrypted** in `marlin_second_factors` with the
  [column encryption keys](data.md#encrypted-columns). Tests get random keys; for other profiles,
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

`SmsClient` here stands for your provider's API, such as a [generated HTTP client](http-client.md).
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

### One-time codes

`OneTimeCodes` (marlin-otp) is the same machinery for your own flows, such as confirming an
email address or a payment. `marlin add otp` (after `marlin add postgres`; accounts aren't needed)
writes `otp/OtpModule`, which provides `OneTimeCodes` on the database, and the
`marlin_one_time_codes` migration if it isn't there. Inject `OneTimeCodes` where you need it:

```java
OneTimeCodes.Issued issued = codes.issue("verify-email", account.id());
mailer.send(Email.to(address).subject("Confirm your email").text("Your code is " + issued.code()));
...
if (!codes.verify("verify-email", account.id(), submitted)) {
    throw new HttpStatusException(400, "That code isn't right, or it expired.");
}
```

A code is 6 digits (`marlin.one-time-codes.length`), works once, lasts 10 minutes (`ttl`), and
allows 5 wrong tries (`max-attempts`). Issuing again replaces it, but not within 30 seconds
(`resend-after`), which answers 429. Only a salted hash is stored: `DatabaseOneTimeCodeStore`
shares codes between instances, `InMemoryOneTimeCodeStore` keeps them in one.

### Sign-in with Google, GitHub and others

`marlin add oauth2` (after `marlin add accounts`) adds `marlin-oauth2`: users sign in with an
identity provider and get an ordinary marlin-accounts sign-in. Turn a provider on by setting its
client id and secret from the provider's developer console:

```yaml
marlin:
  oauth2:
    base-url: ${OAUTH2_BASE_URL:http://localhost:6275}   # this API's public address
    redirect-to: https://app.acme.dev/signed-in           # where browsers land afterwards
    allowed-redirects: https://app.acme.dev/,com.acme.app:/oauth
    providers:
      google:
        client-id: ${GOOGLE_CLIENT_ID:}
        client-secret: ${GOOGLE_CLIENT_SECRET:}
      github:
        client-id: ${GITHUB_CLIENT_ID:}
        client-secret: ${GITHUB_CLIENT_SECRET:}
      keycloak:                                             # any OpenID Connect provider
        issuer-uri: https://id.acme.dev/realms/acme
        client-id: acme-web
        client-secret: ${KEYCLOAK_CLIENT_SECRET:}
```

`google`, `microsoft` (with `tenant`, default `common`), `gitlab` and `github` know their
endpoints; any other name needs `issuer-uri`, whose discovery document gives the rest. Register
`<base-url>/auth/oauth2/<provider>/callback` as the redirect URI at each provider. Sign in with
Apple isn't supported yet.

| Route | Does |
| --- | --- |
| `GET /auth/oauth2` | The providers that are on, to show buttons for |
| `GET /auth/oauth2/{provider}` | Sends the browser to the provider; link a sign-in button here |
| `GET /auth/oauth2/{provider}/callback` | Where the provider sends the browser back |
| `POST /auth/oauth2/token` | Swaps the one-time `code` of `mode=code` for tokens |
| `GET /auth/me/identities` | The providers linked to the signed-in account |
| `POST /auth/me/identities/{provider}` | Returns a `url` that links the provider to the account |
| `DELETE /auth/me/identities/{provider}` | Unlinks it; 409 when it's the only way into the account |

**Each sign-in uses the authorization code flow with PKCE, `state` and `nonce`.** The flow's
secrets ride in a 10-minute encrypted `HttpOnly` cookie (its key comes from `auth.jwt-secret`),
so any instance can take the callback. The callback checks `state`, exchanges the code, and checks
the ID token's signature, issuer, audience, expiry and nonce. GitHub isn't OpenID Connect, so its
user API is read with the access token instead.

**Where the browser lands.** Pages on this API's site get the session cookie and land on
`redirect-to`. Single-page apps on another origin and mobile apps start with
`?mode=code&return_to=<address>` and land with `?code=`, which they post to
`/auth/oauth2/token` within a minute for tokens. Tokens never appear in a URL. `return_to` must
be under `redirect-to` or one of `allowed-redirects`, or a path on this site, so the flow can't
send users to another site. An account with a second factor lands with
`?second_factor=<challenge>&methods=...` instead (or gets the challenge from
`/auth/oauth2/token`), and finishes as a password sign-in does. The provider's own second factor
isn't assumed. Tokens from a provider sign-in carry `amr: ["fed"]`.

**Accounts.** Each provider identity is linked to one account in `marlin_external_identities`.
The first sign-in creates an account without a password. **An existing account is never linked
by its email alone**, because whoever registered that email first may not own it: the browser
lands with `?error=account_exists`. The user signs in with the password, then
`POST /auth/me/identities/{provider}` returns a link address on this API. Opening it within five
minutes runs the same flow and links the provider. The address works once. Emails the provider
doesn't mark verified aren't used at all: `email_verified`, Microsoft's `xms_edov` (an optional
claim to turn on in the app registration) or GitHub's primary verified email. Set
`marlin.oauth2.sign-up: false` to let in linked identities only.

Failures land on the return address with `?error=`: `access_denied` (the user declined),
`account_exists`, `no_verified_email`, `no_account` (sign-up is off), `identity_taken` (linked to
another account), `already_linked` (the account has another identity at that provider), `locked`
or `sign_in_failed`. Each one is an `oauth2.sign-in` audit event with the reason.

Test sign-ins with `StubOidcProvider` from marlin-testing, which checks PKCE and signs ID tokens
like a real provider. The generated `OAuth2ControllerTest` shows how.

### Devices

`marlin add devices` (after `marlin add accounts`) adds `marlin-devices`. Every sign-in records
the device it came from, so users can see where they're signed in and sign a lost phone out, and
the app can ask for more on a device the account hasn't used.

The generated TypeScript client identifies the device on its own: it makes a random key once,
keeps it in the browser's storage and sends it as `X-Device-Id` on every request. Its details
(platform, browser, OS, language, timezone, app version) go once per page load as
`X-Marlin-Device`. Other clients send a random key of 22 to 128 letters, digits, `-` or `_` per
device. The server keeps only a hash of the key.

`marlin add devices` writes `DevicesController`, which you can edit like your own code:

| Route | What it does |
| --- | --- |
| `GET /me/devices` | The account's devices, most recently used first; the caller's has `current: true` |
| `PATCH /me/devices/{id}` | Renames one, with `{ "name": "Work laptop" }` |
| `DELETE /me/devices/{id}` | Signs it out: its refresh tokens and sessions stop working |
| `POST /me/devices/sign-out-others` | Signs out every other device; with [second factors](#second-factors), needs a recent one |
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

#### The caller's device in business logic

Inject `DeviceContext` to decide on the caller's device anywhere in a request:

```java
@Post("/payouts")
public Payout create(@Body NewPayout request) {
    if (device.isNew() && request.amount().compareTo(LIMIT) > 0) {
        throw new HttpStatusException(403, "Large payouts can't be made from a new device for a day. Try again tomorrow.");
    }
    return payouts.create(request);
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

### Networks

`marlin add network` adds `marlin-network`, which says what network each caller comes from, for
business logic and, later, risk checks. Inject `NetworkContext`:

```java
if (network.isTor().confirmed() || (network.isNewForAccount() && !network.country().equals(Optional.of("NG")))) {
    return review(transfer, "a transfer from Tor or from a new address abroad");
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

## Calling from browsers (CORS)

Browsers only let pages on other origins read the API's responses when the API allows it.
`marlin add cors` adds the settings, read from `CORS_ORIGINS`:

```yaml
marlin:
  cors:
    origins: ${CORS_ORIGINS:}          # https://app.example.com,https://*.preview.example.com
    credentials: ${CORS_CREDENTIALS:false}
```

With `origins` set, Marlin answers preflight `OPTIONS` requests before routing and access
checks, and adds the CORS headers to every other response from those origins, errors included,
so the page can read a 401 or 422. A preflight from an origin that isn't listed gets 403 saying
which setting to change.

| Key | Default |
| --- | --- |
| `origins` | None: CORS is off. Exact origins, `https://*.example.com` for subdomains, or `*` for any |
| `credentials` | `false`. `true` lets pages send cookies; needs listed origins, not `*` |
| `methods` | GET, HEAD, POST, PUT, PATCH, DELETE |
| `headers` | Content-Type, Authorization, Idempotency-Key, X-CSRF-Token, X-Request-Id |
| `expose-headers` | X-Request-Id, Location, Retry-After, RateLimit-Limit, RateLimit-Remaining, RateLimit-Reset, Idempotent-Replayed, WWW-Authenticate (so a frontend on another origin can see a step-up challenge). `Marlin-Api` is always added, so the TypeScript client can tell when it's out of date |
| `max-age` | 10m: how long browsers reuse a preflight answer |

Origins are written as browsers send them, without a path or trailing slash; the app doesn't
start with `https://app.example.com/` or `null`, and the error says what to write. Responses
carry `Vary: Origin` so caches keep each origin's answer apart.

## Security headers

Every response, errors included, carries headers that tell browsers to treat it as API data:

| Header | Default |
| --- | --- |
| `X-Content-Type-Options` | `nosniff` |
| `X-Frame-Options` | `DENY` |
| `Content-Security-Policy` | `frame-ancestors 'none'` |
| `Referrer-Policy` | `no-referrer` |
| `Cache-Control` | `no-store` |
| `Strict-Transport-Security` | `max-age=31536000` (browsers only apply it over HTTPS) |

A handler that sets one of these headers itself wins, such as `Cache-Control: max-age=60` on a
public catalogue. Change a default, or drop it with `off`, using the header's name in lower case:

```yaml
marlin:
  security-headers:
    strict-transport-security: max-age=63072000; includeSubDomains
    cache-control: off
```

`marlin.security-headers.enabled: false` turns them all off, for an app behind a gateway that
sets its own.

## Limiting sign-in attempts

`marlin add accounts` puts `@RateLimit` on the routes anyone can call: 10 sign-ins a minute per
client address, 10 registrations an hour, 30 refreshes a minute, and 5 password changes per
15 minutes per account. Together with the lockout after repeated wrong passwords, that slows
password guessing both against one account and across many. Behind a proxy, set
`marlin.server.trusted-proxies` so the limit counts clients, not the proxy. See
[Rate limits](interceptors.md#rate-limits).

## Audit events

Marlin records security events as they happen, to the `dev.blackmarlin.audit` logger: successes
at INFO, failures and denials at WARNING. With JSON logs each event is a line with its fields:

```json
{"time":"2026-12-18T09:12:44.101Z","level":"WARN","logger":"dev.blackmarlin.audit","requestId":"9c1e40aa",
 "message":"account.sign-in failure","action":"account.sign-in","outcome":"failure",
 "target":"3b0c…","request":"POST /auth/sign-in","ip":"203.0.113.7","method":"token","reason":"wrong-password"}
```

| Action | Outcome | When |
| --- | --- | --- |
| `account.register` | success, failure (`email-taken`) | An account is created |
| `account.sign-in` | success; failure (`wrong-password`, `unknown-account`); denied (`locked`, `disabled`) | Every password check, by token or session (`method`) |
| `account.locked` | denied | Too many wrong passwords lock the account |
| `account.refresh-token-reused` | denied | A replaced refresh token came back; that sign-in is revoked |
| `account.sign-out`, `account.sign-out-everywhere` | success | Tokens and sessions are revoked |
| `account.password-change` | success, failure (`wrong-password`) | |
| `account.roles-change`, `account.disabled`, `account.enabled` | success | |
| `api-key.issued`, `api-key.revoked` | success | Issued keys; the key itself is never recorded |
| `access.role-granted`, `access.permission-granted`, … | success | Every `AccessAdmin` change |
| `access.denied` | denied | A 403 for a missing role, permission, group or rule |
| `session.csrf-rejected` | denied | A cookie request without the right `X-CSRF-Token` or `_csrf` field |
| `rate-limit.exceeded` | denied | The first refusal of a burst, not every one |

Each event carries the caller (`actor`) when signed in, what it was done to (`target`), the
request, its id and the client address. Events never hold passwords, tokens or keys, and a
sign-in with an unknown email doesn't record the email: people type passwords into the wrong
field. A 401 for a missing credential isn't recorded; it's an ordinary request without sign-in.

Record your own with the same fields:

```java
Audit.success("order.refunded", order.id(), Map.of("amount", amount));
```

To keep events somewhere else as well, such as a table or a SIEM, provide an `AuditSink`:

```java
@Provides
static AuditSink auditTable(Db db) {
    return event -> db.update("insert into audit_events (at, action, outcome, actor, target, ip) values (?, ?, ?, ?, ?, ?)",
        event.at(), event.action(), event.outcome().label(), event.actor(), event.target(), event.ip());
}
```

Sinks run on the request's thread; a slow destination should queue. A sink that throws is
logged and doesn't fail the request. Set `marlin.audit.log: false` when a sink keeps the events
and the log shouldn't. In tests, provide a sink that keeps events in a list and assert on it.

## Hashing and encrypting

`marlin-security` (`marlin add security`) has both, so an app that keeps its own secrets doesn't
need `marlin-accounts` for them.

**Hashing.** `PasswordHasher` writes Argon2id hashes in PHC format, at OWASP's minimum by
default (19 MiB, 2 iterations). Use it for anything you check but never read back: passwords,
PINs, recovery codes.

```java
PasswordHasher hasher = PasswordHasher.argon2id();
String stored = hasher.hash(pin);                    // $argon2id$v=19$m=19456,t=2,p=1$...
if (hasher.verify(attempt, stored) && hasher.needsRehash(stored)) {
    stored = hasher.hash(attempt);                   // made with older settings; store the new one
}
```

**Encrypting.** `Encryptor` is AES-256-GCM, for values you need back: API tokens of your users'
other accounts, documents, anything outside a database column. The second argument names what
the value is; a value only decrypts with the same name, so one copied into another field fails
instead of reading as the other's.

```java
@Provides
Encryptor encryptor(Config config) {
    return Encryptor.require(config);                // fails at startup without keys, naming the fix
}

String sealed = encryptor.encrypt(token, "integrations.github-token");
String token = encryptor.decrypt(sealed, "integrations.github-token");
String lookup = encryptor.index(email, "invites.email");   // a keyed hash, to find equal values
```

The keys are the same ones [encrypted columns](data.md#encrypted-columns) use, under
`marlin.encryption`:

```bash
marlin secrets set marlin.encryption.keys.k1 --generate --profile prod
marlin secrets set marlin.encryption.index-key --generate --profile prod   # for index(...)
```

Each value records its key's id, so after you add `k2` and set `marlin.encryption.primary: k2`,
new values use `k2` and old ones still decrypt until you re-encrypt them and remove `k1`. The test
profile makes random keys when none are set. `marlin.data.encryption`, the settings' earlier
name, still works; `marlin doctor` suggests renaming it.

## Masking values in responses

`@Mask` hides a value in the JSON a caller receives, while the app keeps the real one:

```java
public record CustomerView(UUID id, String name,
                           @Mask(keepLast = 2) String taxId,                       // "******56"
                           @Mask(style = Mask.Style.EMAIL) String email,           // "a******@example.com"
                           @Mask(unless = "customers.read-pii") String iban) {     // "******", or the IBAN
}
```

- Styles: `FULL` (`******`, the default), `keepFirst` and `keepLast` characters, `EMAIL` (first
  letter and domain) and `PHONE` (country code and last two digits). A mask is always six stars,
  so it doesn't give away the value's length.
- `unless` names a permission. A signed-in caller who holds it sees the value; everyone else, and
  anything outside a request, sees the mask.
- It applies to HTTP responses and to tool results that [AI agents and MCP clients](agentic.md)
  read. Values Marlin stores and reads back (`@Json` columns, queue payloads, sessions) keep the
  real value.
- It works on fields, getters and record components, in DTOs and entities alike, and in nested
  records and lists.
- It doesn't change `toString()`, logs or [audit events](#audit-events): log ids, not records.
  A value that must never be printed is a `Secret` ([configuration](configuration.md#secrets)).

To keep a value encrypted in the database too, see [encrypted columns](data.md#encrypted-columns).

## The caller in a handler

`@CurrentUser Principal caller` gives the signed-in caller: `subject()`, `roles()`,
`permissions()` and `claims()`. The route's access check runs first, so it's never `null`.
Outside parameters, `Principal.current(ctx)` returns it.

## In tests

Tests don't need real tokens. In a `@MarlinTest`, sign in a test user for one test or a whole
class:

```java
@Test
@WithUser(subject = "ada", roles = "ADMIN")
void adminsCanDelete(TestClient client) {
    assertEquals(204, client.delete("/orders/7").status());
}

@Test
void othersCant(TestClient client) {
    var response = client.as(TestUser.of("bob").roles("USER")).delete("/orders/7");
    assertEquals(403, response.status());
}
```

Only apps started by `TestApp` accept test users, and only from their own client. Generated
controller tests use `@WithUser` once the app has security. For `@SecondFactor` routes,
`TestUser.of("ada").secondFactor()` signs in with one just now, and `.secondFactorAt(instant)`
with an older one.

`marlin new` also writes an `AccessTest` that calls every protected route as a stranger: 401
without credentials, 403 for a signed-in caller without the route's roles or permissions, and
401 for one without a `@SecondFactor` route's second factor. New routes are covered without
writing anything:

```java
@MarlinTest(AppModule.class)
class AccessTest {

    @TestFactory
    Stream<DynamicTest> everyProtectedRouteRefusesStrangers(TestApp app) {
        return AccessContract.verify(app);
    }
}
```

Rules need real data, so `AccessContract` checks only their 401. Test a rule's yes and no with
`client.as(TestUser.of("ada"))`.
