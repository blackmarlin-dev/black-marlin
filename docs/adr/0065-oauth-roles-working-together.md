# 0065. OAuth roles working together: identity in the workspace, one scope vocabulary, calls on a user's behalf

**Status:** In progress: phase 1 of 4 built · **Date:** 2026-12-25 · **Builds on:** [0015](0015-security-deny-by-default.md), [0027](0027-oauth2-sign-in-and-service-tokens.md), [0032](0032-service-names-and-contracts.md), [0056](0056-workspaces-and-libraries.md) · **With:** [0066](0066-marlin-gateway.md)

## Context
OAuth 2.0 split one job into roles, so that an app never sees a user's password and a token can
be limited in scope and time:

- the **authorization server** signs the user in and issues tokens (Keycloak, Zitadel, Auth0,
  Entra ID, Cognito, Okta);
- a **client** gets tokens: a web or mobile app for a user, or a service for itself;
- a **resource server** is an API that accepts tokens.

Marlin covers the roles one by one. `JwtAuthenticator` makes any app a resource server (ADR 0015,
S4). marlin-oauth2 signs users in with a provider, and marlin-client fetches client-credentials
tokens for calls between services (ADR 0027). Marlin isn't an authorization server, by design
(ADR 0027, "Not doing").

Feedback from a developer shown Marlin: security that took a week in Spring Security took
minutes, and the next pain is **running the roles together**. With several services, the hard part
isn't any one role. It's keeping the pieces consistent:
- the issuer URL, each service's audience, the scopes each caller asks for, and the roles
  each route needs;
- running an identity provider locally with the right clients and test users;
- calling another service on a user's behalf;
- keeping tokens out of the browser;
- testing a whole flow end to end.

Today each of those is hand-written configuration in several apps and in the identity provider's
admin console. Mistakes there show up as 401s at runtime, or worse, as routes that accept tokens
meant for another service.

Spring needs three projects for this (Authorization Server, Resource Server, OAuth2 Client), each
with its own configuration classes. Quarkus OIDC and Dev Services start a Keycloak in dev but
leave the cross-service wiring to the app.

## Decision

### I1. Claims and scopes, read the standard ways
- `JwtAuthenticator`'s roles and permissions claims accept paths, so Keycloak's nested
  `realm_access.roles` and `resource_access.<client>.roles` work without a custom authenticator,
  as do Auth0 namespaced claims.
- `permissionsClaim("scope")` on the builder is the documented setting for service tokens: OAuth
  scopes become permissions, and `@Permission("invoices:write")` reads them like any other
  permission. The issuer, audience and both claim names also become config
  (`marlin.security.jwt.*`), so I3 can set them per profile without code.
- Nothing changes for one app with one issuer.

### I2. `marlin identity check`: one vocabulary, checked
The access map already lists, per app, the roles and permissions each route needs (ADR 0015). The
CLI reads every app's metadata in the workspace together with each `marlin.clients.*.oauth2`
block, and fails when:
- a caller asks for a scope the target app never checks (a typo, or a stale scope);
- a protected route needs a permission that no client and no role in the identity setup can
  grant (a route nobody can call);
- two apps share an audience, so one's tokens would be accepted by the other.

It runs in CI next to `marlin security diff`.

### I3. `marlin add identity`: an identity provider in dev, generated from the apps
- In a workspace or a single app, `marlin add identity` (Keycloak by default; `--provider
  zitadel`) adds the provider to `compose.yaml` and writes its import file from the apps:
  - each app becomes a resource server with its service name (ADR 0032) as its audience;
  - each app's permission catalog becomes client scopes;
  - each caller listed in `marlin.clients` gets a confidential client with the scopes it asks for;
  - browser apps get a public client with PKCE;
  - dev users get the roles found in the access map.
- The dev profile points every app at the local issuer. Other profiles keep reading the issuer,
  audience and client secrets from their own config and secrets (ADR 0024), so production uses the
  real provider.
- Rerunning after an app adds routes or scopes updates the import file and keeps manual edits,
  like other generated deployment files (ADR 0017).

### I4. Calling a service on a user's behalf
Forwarding the user's token (`forward-authorization`, ADR 0018) sends a token whose audience is
the first service, so the second service should refuse it. marlin-client gains token exchange
(RFC 8693, deferred in ADR 0027):

```yaml
marlin:
  clients:
    billing:
      url: http://billing
      oauth2:
        on-behalf-of-user: exchange   # or: forward (today's behaviour), none
        audience: billing
        scope: invoices:read
```

The downstream service gets a token with its own audience, the user as subject, and the calling
service in `act`, so its access rules and audit logs (ADR 0061) see both. Exchanged tokens are
cached per user and target until shortly before they expire.

### I5. Tokens out of the browser
A backend-for-frontend keeps tokens on the server: the browser holds a session cookie with CSRF
protection (ADR 0015, S5b), and the server refreshes tokens and attaches them to calls. This is
built once in marlin-oauth2, for an external provider as well as for marlin-accounts, and used by
a single app or by marlin-gateway (ADR 0066), where most teams will want it.

### I6. Testing the flow end to end
`StubOidcProvider` (marlin-testing) gains the client-credentials grant and token exchange, and a
workspace test can start several apps against one stub issuer. A test then covers a user
signing in, the gateway, and two services calling each other, without Docker. `@WithUser` stays
for unit and slice tests.

### I7. Seeing it in dev
The Dev UI's Security section shows, for a request, the token's claims, the `Principal` they
became, and which route rule let the request in or refused it.

## Phases
1. I1 and I2: claim paths, scopes as permissions, `marlin identity check`.
2. I3: `marlin add identity` with Keycloak, then Zitadel.
3. I4 and I6: token exchange and the end-to-end test kit.
4. I5 with marlin-gateway (ADR 0066), then I7.

All after launch. Phases 1 and 2 don't need the gateway; phase 4 is built with it.

## Not doing
- **Being an authorization server** (consent screens, dynamic client registration, a login UI for
  third-party apps), as ADR 0027 decided. Running one well means a security team and constant
  attention; the providers above do it, and I3 makes them easy to run in dev. A small first-party
  token issuer could be its own ADR if apps need one.
- **Opaque token introspection (RFC 7662)** for now; it can follow as another `Authenticator`.
- **A Marlin admin console for the identity provider.** I3 writes its import file; the provider's
  own console stays the place for production changes.

## Consequences
- A workspace's security setup can be checked before it runs: a scope typo or an unreachable
  route fails CI, not a request in production.
- Local development gets a real identity provider with the apps' own clients, scopes and users,
  from one command.
- The identity provider's import file becomes generated code the team reviews, like the
  Dockerfile and compose file.

## Phase 1 as built (2026-12-28)

- **Claim paths.** `rolesClaim(...)` and `permissionsClaim(...)` take several claims, merged; a
  dotted name is a path into nested claims (`realm_access.roles`,
  `resource_access.orders.roles`), and a claim whose whole name has dots, such as Auth0's
  `https://acme.dev/roles`, is found by its name first.
- **Config.** The keys sit under the authenticator's own prefix rather than
  `marlin.security.jwt.*`: `fromConfig(config, "auth")`, which generated apps use, reads
  `auth.roles-claim` and `auth.permissions-claim` (names separated by commas) beside
  `auth.issuer-uri` and `auth.audience`. `marlin add security` writes both keys with their
  defaults and a Keycloak example.
- **`marlin identity check`** runs in a workspace or a folder of services. For the base config
  and each profile file except test, it reads each app's `auth.audience`, each caller's
  `marlin.clients.<name>.oauth2.scope` and `.audience` for calls to the other apps, and each
  app's compiled access map (route and rpc permissions, permission groups and the permission
  catalog). It fails, with exit status 1, on a scope the target never checks (naming the closest
  one when it looks like a typo), an audience the target doesn't accept, and an audience two
  apps accept. Sign-in scopes (`openid`, `profile`, `email`, `address`, `phone`,
  `offline_access`) are ignored.
- **A route nobody can call** moves to phase 2. Which role grants which permission lives in the
  identity provider, so it can be checked once `marlin add identity` writes that setup; the
  access map alone can't say.
- Tests: `TokensTest` (nested, namespaced and merged claims; scopes as permissions; the config
  keys) and the CLI's `identity` tests.
