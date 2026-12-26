---
title: Accounts and sessions
---

# Accounts and sessions

`marlin add accounts` keeps users in the app's own database: registration, passwords, tokens for
APIs and mobile apps, and cookie sessions for browsers. Multi-factor authentication (MFA) and
one-time passwords (OTP) are features of their own: see [MFA](second-factors.md) and
[OTP](one-time-codes.md).

## Accounts and passwords

When the app keeps its own users instead of using an identity provider, `marlin add accounts`
(after `marlin add postgres` and `marlin add security`) adds `marlin-accounts`, a migration with
the `marlin_accounts`, `marlin_refresh_tokens`, `marlin_api_keys` and `marlin_sessions` tables,
and an `AccountsModule` in `accounts/` with an `AccountsController` where the project's
[layout](../cli/overview.md#project-layouts) puts controllers (`accounts/controller/` in the default layer layout):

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
[Multi-factor authentication](second-factors.md) (MFA, 2FA) comes with `marlin add mfa`, and
[one-time passwords](one-time-codes.md) (OTP) for your own flows with `marlin add otp`.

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

Inject `Accounts`, which `AccountsModule` provides, to manage accounts from code:

```java
@Injectable
public class UserAdmin {

    private final Accounts accounts;

    public UserAdmin(Accounts accounts) {
        this.accounts = accounts;
    }

    public void suspend(String accountId) {
        accounts.setDisabled(accountId, true);   // can't sign in; refresh tokens revoked
        accounts.signOutEverywhere(accountId);
    }

    public void makeAdmin(String accountId) {
        accounts.setRoles(accountId, Set.of("ADMIN"));   // in the next access token
    }
}
```

Roles on the account go into its tokens. To manage roles and permissions in the database
instead, use `marlin add access`: the account id is the subject `AccessAdmin` grants to.

**Issued API keys.** `AccountsModule` also provides `IssuedApiKeys` and an
`ApiKeyAuthenticator` that reads them, so services can call with `X-Api-Key`:

```java
@Controller("/api-keys")
public class ApiKeysController {

    private final IssuedApiKeys keys;

    public ApiKeysController(IssuedApiKeys keys) {
        this.keys = keys;
    }

    @Post
    @Roles("ADMIN")
    @Status(201)
    public Map<String, String> issue(@Body IssueKey request) {
        var service = new Principal("service:" + request.service(),
            Set.of("SERVICE"), Set.of(), Map.of());
        IssuedApiKeys.Issued issued = keys.issue(request.name(), service, null);
        // the key is shown once; only its hash is kept
        return Map.of("id", issued.id(), "key", issued.key());
    }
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
  HTML forms send it in a hidden `_csrf` field instead: [rendered views](../techniques/templates.md#forms-and-csrf)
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
`InMemorySessionStore`; `RedisSessionStore` keeps them in [Redis](../data/redis.md).

## Limiting sign-in attempts

`marlin add accounts` puts `@RateLimit` on the routes anyone can call: 10 sign-ins a minute per
client address, 10 registrations an hour, 30 refreshes a minute, and 5 password changes per
15 minutes per account. Together with the lockout after repeated wrong passwords, that slows
password guessing both against one account and across many. Behind a proxy, set
`marlin.server.trusted-proxies` so the limit counts clients, not the proxy. See
[Rate limits](../overview/interceptors.md#rate-limits).
