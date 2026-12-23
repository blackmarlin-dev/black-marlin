# 0015. Security: deny by default, access checked at build time

**Status:** accepted; S1–S5 built · **Date:** 2026-12-17

## Context
Broken access control tops OWASP's ranking of web application risks. In NestJS a route is public
until someone remembers `@UseGuards`. Spring Security's rules are SpEL strings checked only when a
request arrives. Neither shows who can call what without reading every controller. Today
`marlin-security` has an HS256 `JwtGuard` (which accepts tokens without `exp` and doesn't check
`aud` or `nbf`), `RoleGuard` and `@CurrentUser`.

## Decision
- **Deny by default.** Every route, directly or through its controller, declares `@Public`,
  `@Authenticated`, `@Roles` or `@Permission`. A route that declares none fails the build.
- **`@Roles` and `@Permission` take lists.** `@Permission` takes permission names (`value`), typed
  rules (`rule`, classes implementing `Rule<T>` whose input the processor matches to a route
  parameter), or both. A list matches ANY item by default (like Spring's `hasAnyRole`);
  `match = ALL` requires every item. One exception: an annotation that mixes names and rules must
  state `match`, because "a permission or the ownership rule" is rarely what's meant and would
  silently open the route. The access map prints the meaning ("ADMIN or SUPPORT"). An optional
  permission catalog makes unknown names a build error.
- **Groups.** `@RoleGroup("ENGINEERING")` and `@PermissionGroup("EDITOR")` take group names (ANY by
  default, `match = ALL`). Groups are defined once in an `@AccessGroups` class as typed constants:
  `RoleGroup.of(...)` and `PermissionGroup.of(...)` for members in code, `RoleGroup.stored()` and
  `PermissionGroup.stored()` for members managed in the database. Annotations can't hold a `List`,
  so routes name the group and the processor resolves the constant: an unknown name, or a role group
  used as a permission group, fails the build. Group names always live in code; only stored members
  are data, shown as "members in database" in the access map. A stored group without a database
  `AccessSource` fails startup with "run `marlin add access`". Docs steer routes toward the exact
  `@Permission` and use permission groups mainly for granting access. (Built differently: groups
  are annotated String constants; see "As built (S3)".)
- **Requirements live in code, holders anywhere.** What a route requires is fixed in source and
  visible in the access map. Who holds a role or permission comes from an `AccessSource`: token
  claims (default), the database (`marlin-access`: roles, permissions, role groups, role
  inheritance, cached per user with `invalidate`), or the developer's own. The permissions used in
  code are synced to the database at startup.
- **The access map** goes into `marlin-metadata.json`, `marlin routes` (an ACCESS column) and OpenAPI.
  `marlin security diff <ref>` fails CI when a route becomes more open. Generated access tests check
  401/403 on every protected route. `@WithUser` sets the caller in tests.
- **Accounts** (`marlin-accounts`): Argon2id via Bouncy Castle, starting at OWASP's minimum
  (19 MiB, 2 iterations), stored in PHC format and re-hashed on sign-in when settings change.
  Sign-in, refresh-token rotation with reuse detection, cookie sessions with CSRF. Storage sits
  behind `UserStore`/`RefreshTokenStore`: in memory, on `Db` now, on marlin-data later.
- **Tokens:** `exp` required by default, `aud`/`nbf` checked, RS256/ES256, JWKS rotation, OIDC
  resource server, hashed API keys. JDK crypto only.

## Plan
S1 deny by default, annotations, access map, JWT fixes, `@WithUser`. S2 rules, catalog,
generated access tests, `security diff`. S3 `AccessSource` and `marlin-access`. S4 JWKS, OIDC,
API keys. S5 accounts: S5a passwords, sign-in, refresh tokens and issued API keys; S5b cookie
sessions with CSRF. S6 rate limiting, security headers, audit events. Later, with
marlin-data: `@OwnedBy` and tenant scoping applied to every generated query.

## As built (S1)
- `Principal`, `Authenticator` and `@CurrentUser` live in core (`dev.blackmarlin.core.access`),
  so apps with their own authenticators, and the testing kit, don't need marlin-security.
  Routes ask each `Authenticator` provider in turn; an app with protected routes and none
  doesn't start. `JwtAuthenticator` replaces `JwtGuard`; `@Roles` replaces `RoleGuard`.
- A method's access annotations replace its controller's. `@Roles` and `@Permission` on one
  element are both required.
- `marlin add security` also writes `auth/AuthModule` with a `JwtAuthenticator`. `marlin g`
  makes new controllers `@Authenticated` once security is added, `@Public` before, and their
  tests use `@WithUser`.
- Test users (`@WithUser`, `client.as(TestUser...)`) travel in a header carrying a secret made
  for one `TestApp`, so only that app's client can use them.

## As built (S2)
- `Rule<T>` (`allows(Principal caller, T value)`) lives in core. The processor reads `T` from the
  rule's declared supertype and passes the one route parameter assignable to it, or the one
  `param` names; `Rule<Context>` gets the request. None, several, a raw `T` or an uninjectable
  rule fail the build. Rules are providers when listed, else built once with their public
  no-argument constructor.
- Rules run inside the generated handler, after binding and validation, as plain Java
  (`caller.hasPermission(...) || ownsOrder.allows(caller, id)`), and throw
  `AccessCheck.denied(...)` for 403. With `match = ALL` the permission names stay in the access
  middleware, so a caller without them is refused before binding; with `match = ANY` the names
  are checked together with the rules, since either may let the caller in.
- `@RoleCatalog` and `@PermissionCatalog` mark classes of `public static final String`
  constants. Once one exists, unknown names fail the build with the closest name as a
  suggestion. The catalogs go into the metadata's `catalog` section for S3's permission sync.
- `AccessContract.verify(TestApp)` (marlin-testing) turns every protected route into dynamic
  tests: 401 anonymously, and 403 for a signed-in stranger when the route names roles or
  permissions. `marlin new` writes an `AccessTest` that calls it.
- `marlin security lock` writes `access.lock.json`; `marlin security diff [--against <ref>]`
  compares the compiled app with it (via `git show` for a ref) and exits 1 when a route is more
  open: public, a requirement dropped, a name added to an ANY list or removed from an ALL list,
  or ALL turned into ANY. Rules count as names in their `@Permission` requirement. New public
  routes fail too; new protected, tighter and removed routes are listed. Stale metadata is an
  error, so CI must build first.

## As built (S3)
- **Groups are annotated String constants, not `RoleGroup.of(...)` objects.** The processor
  can't read a field's initializer through the annotation processing API, and Gradle wraps the
  processing environment, so javac's tree API isn't available either. A group is a
  `static final String` whose value is its name, marked `@RoleGroup.Members({...})`,
  `@RoleGroup.Stored`, or the `@PermissionGroup` equivalents. No `@AccessGroups` class is needed,
  and routes can name the constant (`@RoleGroup(Groups.ENGINEERING)`). Groups must be defined
  in the app's own sources.
- A role group is satisfied by any one of its roles, a permission group by all of its
  permissions; the annotation's `match` combines several groups. The wiring passes each group
  as `AccessGroup.of(name, members...)` or `AccessGroup.stored(name)`.
- `AccessSource` (core) resolves the authenticator's principal once per request; at most one
  may be provided, and the default is the token. An app whose routes use a stored group fails
  at startup unless its source `storesGroups()`.
- `marlin-access`: `DatabaseAccessSource` adds database grants to the token's roles and
  permissions (it doesn't replace them, so test users and identity-provider roles keep working),
  with role inheritance, permission groups granted to roles, a per-caller cache, and
  `AccessAdmin`. Names used in code are inserted at startup (`marlin.access.sync`). The SQL is
  portable (tested on H2 and Postgres) and has no foreign keys, so roles that exist only in the
  database are allowed. `marlin add access` needs postgres, writes the migration, AccessModule
  and, when no module provides a Db, a DatabaseModule.
- `marlin security diff` treats group names like role and permission names, and also fails when
  a code-defined role group gains a member, a permission group loses one, or a group moves to
  the database.
- Cross-instance cache invalidation waits for marlin-redis (ADR 0016).

## As built (S4)
- `JwtAuthenticator` takes exactly one key source: `issuerUri` (OIDC discovery; the document's
  `issuer` must match), `jwksUri`, `publicKey` (PEM or `PublicKey`), or `secret` (HS256).
  `fromConfig(config, "auth")` reads `auth.jwt-secret`, `.issuer-uri`, `.jwks-uri`,
  `.public-key`, `.issuer` and `.audience`, and `marlin add security` now uses it.
- Algorithms: HS256 with a secret only; RS256/384/512 (keys of 2048 bits or more) and
  ES256/384/512 with public keys only. A key's type must fit the token's `alg`, and a JWK's
  `alg` and `use`, when present, must match. RSA-PSS and EdDSA are left out for now.
- Provider tokens need `audience(...)` unless `anyAudience()` is called; the app doesn't start
  otherwise.
- JWKS: fetched lazily, refreshed every 10 minutes, fetched again for an unknown `kid` at most
  every 30 seconds. On failure the last keys keep working; with none, requests get 503, and
  further attempts wait 30 seconds so requests don't queue behind a dead provider.
- API keys: `ApiKeyAuthenticator` looks keys up by `sha256:<hex>` (the format `shasum` prints),
  from keys in code or config, or an `ApiKeyStore`. Keys can expire. A database-backed store
  of issued keys comes with accounts (S5).

## As built (S5a)
- `marlin-accounts` holds `Accounts`, `PasswordHasher` (in marlin-security since ADR 0053), the stores and `IssuedApiKeys`. The store
  interfaces are `AccountStore` (not `UserStore`: "user" already means the caller) and
  `RefreshTokenStore`, with `InMemoryAccountStore` and `Database*Store` on `Db`.
- Argon2id through Bouncy Castle's `Argon2BytesGenerator`, 16-byte salt, 32-byte hash, PHC string
  with unpadded base64. Settings below OWASP's minimum are refused, in tests too, so a test
  config can't leak a weak setting into production. A malformed stored hash never matches.
- Sign-in gives the same 401 for an unknown email and a wrong password, and verifies a decoy
  hash for unknown emails so the timing matches. The wrong-password count is incremented
  atomically in the store; reaching the limit locks for a while and resets the count.
- Access tokens: HS256 via `Jwt.sign` with `auth.jwt-secret`, so the existing `JwtAuthenticator`
  verifies them; the builder refuses an access-token TTL over an hour. Refresh tokens: 32 random
  bytes, stored as `sha256:` hashes, one family per sign-in. `markUsed` is a conditional update
  (`used_at is null`), so two concurrent refreshes of one token can't both succeed; the loser is
  treated as reuse and revokes the family.
- Email and password rules live in `Accounts`, not in the request DTO, so the configured minimum
  length is the only one and both field errors come back together.
- `IssuedApiKeys` implements `ApiKeyStore` over `marlin_api_keys`: `issue`, `revoke`,
  `issuedTo`, `details`. Revoked keys aren't found; expiry is checked by `ApiKeyAuthenticator`.
- `marlin add accounts` needs `postgres` and `security`. It writes the migration (the framework's
  SQL file, included by the CLI), `AccountsModule`, `AccountsController` with request records and
  a test, reuses a module that already builds a `Db`, and registers `AccountsModule`.

## As built (S5b)
- Core: `Cookie` (safe defaults, validated names, values and prefixes), `Context.cookie(name)`,
  `ctx.cookie(Cookie)` and `responseHeader(name)`. The engine SPI's `respond` now takes
  `Map<String, List<String>>`, so a response can carry several `Set-Cookie` lines; the engine
  contract suite checks both engines. `ctx.header("Set-Cookie", ...)` is refused.
- `@Body` refuses a `Content-Type` other than `application/json` or `+json` with 415. HTML
  forms can't send those, so a form on another site can't post a JSON-shaped `text/plain` body
  with the user's cookies (login CSRF included). A missing `Content-Type` is still read.
- `Sessions` in marlin-security is both the session service and an `Authenticator`. The cookie
  holds 32 random bytes and the `SessionStore` only their hash. CSRF is a per-session token
  (synchronizer pattern), required for cookie-authenticated requests other than GET, HEAD and
  OPTIONS; it is returned at sign-in and from `GET /auth/session`, not put in a second cookie.
  Requests with `Authorization` skip the cookie. Idle 30 minutes and absolute 12 hours by
  default; activity is written at most once a minute. Roles are copied into the session at
  sign-in, as they are into tokens; database roles still come from the `AccessSource`.
- `DatabaseSessionStore` and the `marlin_sessions` table live in marlin-accounts (marlin-security
  holds no database code), in their own migration, so rerunning `marlin add accounts` on an
  app from S5a adds it.
- CORS: core's `Cors` is installed from `marlin.cors.*` ahead of other global middleware (after
  the request logger), so preflights are answered before access checks. Origins are validated
  at startup (no paths, trailing slashes or `null`); `https://*.example.com` matches subdomains;
  error responses keep the CORS headers, also when an `ErrorHandler` resets the response;
  disallowed preflights get 403 naming `marlin.cors.origins`. `marlin add cors` adds the keys.

## As built (S6a)
- `@RateLimit(requests, per, by)` on routes or controllers generates a core
  `RateLimitInterceptor`, placed first in the chain (before idempotency and global
  interceptors). Sliding-window counter over fixed windows in a `RateLimitStore`: in memory by
  default, `RedisRateLimitStore` (one Lua call, hashed keys with a cluster hash tag) when
  provided. Refused requests count. 429 carries `Retry-After`; every response carries
  `RateLimit-Limit`, `-Remaining` and `-Reset`. The processor rejects `requests < 1`, a `per`
  that isn't an ISO duration of at least a second, and use off routes. Metadata gains
  `rateLimit`; OpenAPI adds the 429 and `marlin routes` shows the limit.
- `marlin.server.trusted-proxies` (addresses and CIDR ranges, no DNS) and
  `Context.clientAddress()`: the right-most `X-Forwarded-For` hop that isn't trusted. Without
  the setting the header is ignored.
- `SecurityHeaders` middleware, on by default after CORS, sets nosniff, `X-Frame-Options: DENY`,
  `frame-ancestors 'none'`, `no-referrer`, `no-store` and HSTS before routing, so handlers can
  override them. Each is configurable or `off`.
- `reset()` for an `ErrorHandler` now restores the headers set before routing (a snapshot taken
  when routing starts), replacing the special case for CORS headers.
- The accounts template rate-limits register, sign-in, refresh, session sign-in (per IP) and
  password change (per account).

## As built (S6b)
- Core `dev.blackmarlin.core.audit`: `AuditEvent` (at, action, outcome SUCCESS/FAILURE/DENIED,
  actor, target, request, requestId, ip, details), `AuditSink` providers, and `Audit`. The
  static `Audit.success/failure/denied` find the app's audit through the request context (so
  they work in `async` tasks too) and fill in the caller, request and client address; outside a
  request they use the most recently started app's. Events go to the `dev.blackmarlin.audit`
  logger, which marlin-logging renders as JSON fields, unless `marlin.audit.log` is false, and
  to every sink; a failing sink is logged and never fails the request.
- Recorded by Marlin: account register, sign-in (method, reason), lockout, refresh-token reuse,
  sign-out, password, roles, disable/enable; API key issue and revoke; every `AccessAdmin`
  change; `access.denied` for 403s; CSRF rejections; the first refusal of a rate-limit burst.
  No passwords, tokens or keys, and no email for unknown-account sign-ins; 401s aren't recorded.
- No database sink is built in: the guide shows a few-line `AuditSink`, which keeps the schema
  the app's own.

## Consequences
- Existing apps and templates need an access annotation on every controller.
- Groups need a constants class with `@RoleGroup.Members`/`.Stored` fields; small apps that use only
  `@Roles` and `@Permission` don't.
- `marlin-security` holds no database code; `marlin-access` and `marlin-accounts` are opt-in modules.
- Argon2id adds Bouncy Castle, only to apps that use accounts.
