# 0077. Tenants from subdomains

**Status:** In progress: phase 1 of 2 built · **Date:** 2026-12-27 · **Builds on:** [0014](0014-compile-time-data-layer.md), [0015](0015-security-deny-by-default.md), [0047](0047-mongodb-in-marlin-mongo.md)

## Context
`Tenants` (marlin-data, and `MongoTenants`) scopes every query to the current tenant. The
tenant comes from a token claim (`Tenants.fromClaim("tenant")`) or from any function of the
request (`Tenants.from(ctx -> ...)`). Many SaaS apps instead give each customer a host:
`acme.shelf.app`, and later `books.acme.com`. Writing that resolver by hand means parsing
`Host` correctly behind proxies, keeping reserved names out, looking up custom domains, and
deciding what to do when the host and the token disagree, which is where tenant leaks happen.

Both often apply at once. The subdomain says which tenant's site this is; the signed-in user's
token, or the entity being read, says which tenant they belong to. A user of `acme` holding a
valid token must not read `globex` data by visiting `globex.shelf.app`.

## Decision

### Resolving the host
```java
@Provides Tenants tenants() {
    return Tenants.fromSubdomain("shelf.app").orClaim("tenant");
}
```
- `fromSubdomain(base)` takes the left-most label under the configured base domain
  (`marlin.tenants.subdomain.base`, several allowed). The host comes from `Host`, or from
  `X-Forwarded-Host` only when the request came through a trusted proxy (the same rule as client
  IPs, ADR 0044).
- **Reserved names** (`www`, `api`, `app`, `admin`, `static`, `mail` by default, configurable)
  are never tenants. A request to the bare base domain or a reserved name has no tenant; routes
  that need one answer 404.
- **Custom domains.** `.customDomains(lookup)` maps a whole host to a tenant through an app
  function, usually a table. Answers are cached briefly (`marlin.tenants.subdomain.cache`,
  default 60 s), including misses, so an unknown host can't be used to flood the database.
- **Unknown tenants** answer 404 with a problem that doesn't say whether the tenant exists, so
  hosts can't be used to list customers.
- **Dev.** `acme.localhost:6275` works with no hosts-file edits, because browsers resolve
  `*.localhost`. `marlin.tenants.subdomain.base` includes `localhost` in dev automatically, and
  the Dev UI lets you pick a tenant.

### Host and token together
- With both sources, they must agree. `fromSubdomain(...).orClaim(...)` uses the host when
  there is one and the claim otherwise (the API on `api.shelf.app`). When both are present and
  differ, the request is refused with 403 and an audit event. The message in the log names both
  values and the setting; the response names neither.
- `.allowCrossTenant(role)` lets a platform operator with that role visit any tenant's host;
  every such request runs through `acrossTenants`' audit trail.
- **Entities.** Rows already carry the tenant column, and reads and writes are scoped, so an
  entity from another tenant is not found rather than forbidden. A write that sets a different
  tenant id than the resolved one fails before the SQL runs, naming the column.

### Sessions, cookies and CORS
- Session cookies stay host-only by default, so signing in on `acme` doesn't sign you in on
  `globex`. `marlin.accounts.cookie-domain: .shelf.app` is an explicit choice, and then the token
  carries the tenant and the host check above applies.
- CORS: `marlin.cors.origins` accepts `https://*.shelf.app`, matched as one label, never a
  suffix match that would admit `evilshelf.app`.
- OAuth redirect URIs: the docs show one sign-in host (`auth.shelf.app`) redirecting back to the
  tenant host, rather than registering every subdomain with the provider.

### Everywhere else
- Kafka and queue jobs already carry the tenant id. Generated URLs (`links.to(...)`, mail
  templates) use the tenant's host when the request had one.
- The TypeScript client needs no change; it calls whatever host served the page.

## Phases
1. Resolving the host (bases, reserved names, custom domains, unknown tenants, dev), the host and
   the token together, one-label CORS wildcards. Built before launch.
2. The Dev UI's tenant picker, tenant hosts in generated links and mail, the
   `marlin.accounts.cookie-domain` choice, and the sign-in-host recipe for OAuth redirects.

## Not doing
- Path-based tenants (`/t/acme/...`); `Tenants.from` already covers them in a line.
- Issuing TLS certificates for custom domains; that belongs to the ingress or the gateway
  (ADR 0066).

## Consequences
- The common SaaS shape is one line, with the leak case (host and token disagreeing) refused by
  default.
- A `Tenants` resolver can now refuse a request, so resolution moves before access checks; this
  changes no existing app, because `fromClaim` and `from` never refuse.

## Phase 1 as built (2026-12-28)
- **Core:** `dev.blackmarlin.core.access.TenantHosts` holds the host logic, so marlin-data's
  `Tenants` and marlin-mongo's `MongoTenants` share it. Both gained `fromSubdomain(bases...)` and
  the refinements `orClaim`, `reserved`, `customDomains`, `knownBy` and `allowCrossTenant`. A
  refinement on a `Tenants` that isn't from the host fails, naming `fromSubdomain`.
- **Host:** `Host`, or the first `X-Forwarded-Host` value from a trusted proxy. Lowercase, with
  the port and a trailing dot dropped; IP addresses have no tenant. Base domains come from code
  and `marlin.tenants.subdomain.base`, longest first. `localhost` joins them in the `dev`
  profile.
  - Deeper names (`a.b.shelf.app`) and labels that aren't DNS labels answer 404.
  - The host's tenant is worked out once per request.
- **Caches:** custom-domain and `knownBy` answers, misses included, are kept for
  `marlin.tenants.subdomain.cache` (60s). Each cache starts over past 10,000 hosts, so made-up
  hosts can't fill memory.
- **404s:** unknown tenants, and requests with no tenant from either source, answer 404 with
  "Nothing is served at this address. Check the address you used." That replaces the 403 a
  claim-only `Tenants` gives.
- **Host and token:** a mismatch is a 403 whose message names neither tenant. The log names both,
  with the fix (`allowCrossTenant`), and a `tenancy.mismatch` audit event (denied) records it.
  `allowCrossTenant(role)` records `tenancy.cross-tenant` once per request.
- **Resolution stays lazy:** it runs when tenant data or the data scope is first used, not in a
  middleware before the access checks. The claim is only known after the route's access check,
  and a route that touches no tenant data has nothing to leak. Unknown hosts therefore get 404
  only from routes that use tenant data.
- **Entities:** writes naming another tenant already failed before the SQL (`tenantFor` in the
  generated repositories), so nothing changed there.
- **CORS:** `https://*.example.com` now matches exactly one label. It used to match any depth.
- **Tests:** `TenantHostsTest` in marlin-core (8 tests), and `SubdomainTenancyTest` in
  `tests/data` against Postgres over HTTP with `Host` headers.
