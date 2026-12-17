# 0015. Security: deny by default, access checked at build time

**Status:** accepted; S1 and S2 built · **Date:** 2026-12-17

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
  `@Permission` and use permission groups mainly for granting access.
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
API keys. S5 accounts. S6 rate limiting, security headers, audit events. Later, with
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

## Consequences
- Existing apps and templates need an access annotation on every controller.
- Group annotations need an `@AccessGroups` class; small apps that use only `@Roles` and
  `@Permission` don't.
- `marlin-security` holds no database code; `marlin-access` and `marlin-accounts` are opt-in modules.
- Argon2id adds Bouncy Castle, only to apps that use accounts.
