# 0077. Tenants from subdomains

**Status:** proposed, after launch · **Date:** 2026-12-27 · **Builds on:** [0014](0014-compile-time-data-layer.md), [0015](0015-security-deny-by-default.md), [0047](0047-mongodb-in-marlin-mongo.md)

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

## Not doing
- Path-based tenants (`/t/acme/...`); `Tenants.from` already covers them in a line.
- Issuing TLS certificates for custom domains; that belongs to the ingress or the gateway
  (ADR 0066).

## Consequences
- The common SaaS shape is one line, with the leak case (host and token disagreeing) refused by
  default.
- A `Tenants` resolver can now refuse a request, so resolution moves before access checks; this
  changes no existing app, because `fromClaim` and `from` never refuse.
