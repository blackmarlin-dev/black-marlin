---
title: "Multi-tenancy: tenants from subdomains"
---

# Multi-tenancy: tenants from subdomains

Many SaaS apps give each customer an address of their own: `acme.shelf.app`, and later perhaps
`books.acme.com`. With `Tenants.fromSubdomain`, the request's host names the tenant, and every
query of a `@TenantId` entity is scoped to it, as with a token claim
([Multi-tenancy](entities.md#multi-tenancy)).

- `acme.shelf.app` is tenant `acme`. `shelf.app` itself, `www`, `api` and other reserved names
  have no tenant.
- A signed-in caller of `acme` can't read `globex`'s data by visiting `globex.shelf.app`.
- `acme.localhost:6275` works in development, with no hosts-file changes.

## Quick start

Provide `Tenants` from the module that provides `Db`:

```java
package com.example.shelf.database;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Tenants;

@Module(exports = {Db.class, Tenants.class})
public final class DatabaseModule {

    @Provides
    static Db db(Config config) {
        return Db.builder().fromConfig(config, "db").build();
    }

    /** acme.shelf.app is tenant acme; elsewhere, the token's tenant claim. */
    @Provides
    static Tenants tenants() {
        return Tenants.fromSubdomain("shelf.app").orClaim("tenant");
    }
}
```

Run `marlin dev` and open `http://acme.localhost:6275/books`. Browsers send `*.localhost` to
your machine, and `localhost` is a base domain in the `dev` profile, so the request is tenant
`acme`.

## Where the tenant comes from

For each request, the host is read from `Host`. Behind a proxy listed in
`marlin.server.trusted-proxies`, it's read from `X-Forwarded-Host` instead. From anyone else,
`X-Forwarded-Host` is ignored, since any client can send it.

| Host | Tenant |
| --- | --- |
| `acme.shelf.app` | `acme` |
| `shelf.app` | none |
| `www.shelf.app`, `api.shelf.app` | none: reserved |
| `a.b.shelf.app` | refused with 404: one label only |
| `books.acme.com` | from `customDomains`, below |
| `10.0.0.5:6275` | none |

Case, the port and a trailing dot don't matter. The base domains can also come from config,
such as one per environment:

```yaml
marlin:
  tenants:
    subdomain:
      base: [shelf.app, eu.shelf.app]
```

The reserved names are `www`, `api`, `app`, `admin`, `static` and `mail`. Replace them with
`.reserved("www", "api", "status")`.

A request with no tenant can still reach routes that don't use tenant data, such as your
marketing pages on `shelf.app`. A route that uses tenant data answers 404 there.

## The host and the token together

With `.orClaim("tenant")`, the claim is used when the host has no tenant, such as for your API
on `api.shelf.app`. When both name a tenant, they must agree:

| Host | Token's `tenant` | Result |
| --- | --- | --- |
| `acme.shelf.app` | `acme` | tenant `acme` |
| `api.shelf.app` | `acme` | tenant `acme` |
| `acme.shelf.app` | none (public route) | tenant `acme` |
| `globex.shelf.app` | `acme` | 403 |

The refused caller is told only that their account belongs to another organisation. The log
names both tenants, and a `tenancy.mismatch` audit event records it:

```
ada of tenant acme (claim 'tenant') used the host of tenant globex; refused
  with 403. If this caller should reach every tenant, give them a role and use
  allowCrossTenant(role).
```

Your own staff may need to visit any tenant's site. Give them a role and allow it:

```java
return Tenants.fromSubdomain("shelf.app")
    .orClaim("tenant")
    .allowCrossTenant("operator");
```

Each request an operator makes to another tenant's host is recorded as a
`tenancy.cross-tenant` audit event.

Without `orClaim`, the token isn't compared with the host. Use it whenever callers sign in.

## Custom domains

A customer who brings their own domain needs it mapped to their tenant, usually from a table.
Look it up with `customDomains`:

```java
@Provides
static Tenants tenants(Db db) {
    return Tenants.fromSubdomain("shelf.app")
        .orClaim("tenant")
        .customDomains(host -> db.queryOne(
            "select tenant_id from custom_domains where host = ?",
            row -> row.getString(1), host));
}
```

The host arrives in lowercase, without the port. Answers are kept for 60 seconds
(`marlin.tenants.subdomain.cache`), misses too. A flood of made-up hosts therefore doesn't
reach the database once per request.

The certificates for those domains belong to your ingress or load balancer.

## Unknown tenants

Without more, any label is a tenant: `typo.shelf.app` is tenant `typo`, which has no rows. To
answer 404 for tenants that don't exist, say which do:

```java
@Provides
static Tenants tenants(Organisations organisations) {
    return Tenants.fromSubdomain("shelf.app")
        .orClaim("tenant")
        .knownBy(organisations::existsById);
}
```

`Organisations` here is the repository of your organisations' table, whose id is the tenant id,
such as `acme`.

The 404 reads `Nothing is served at this address.`, the same as for any address with nothing
there. Someone guessing hosts can't tell which customers you have. Answers are kept like those
of `customDomains`.

## CORS and cookies

A browser app on each tenant's host calls the API on another origin. Allow them all with one
wildcard:

```yaml
marlin:
  cors:
    origins: ["https://*.shelf.app"]
```

The wildcard matches one label, such as `https://acme.shelf.app`. It never matches
`https://a.b.shelf.app`, and never `https://evilshelf.app`.

Session cookies are set for the exact host, so signing in on `acme.shelf.app` doesn't sign you
in on `globex.shelf.app`.

## MongoDB

`MongoTenants` has the same methods:

```java
return MongoTenants.fromSubdomain("shelf.app").orClaim("tenant");
```

## Testing

Override `Tenants` and send a `Host` header. The JDK's HTTP client sets `Host` itself unless the
test JVM allows it, so add this to `build.gradle.kts`:

```kotlin
tasks.named<Test>("test") {
    systemProperty("jdk.httpclient.allowRestrictedHeaders", "host")
}
```

```java
@Test
void aCallerOfAcmeCantReadGlobex() {
    try (TestApp app = TestApp.builder(AppModule.class).start()) {
        TestClient ada = app.client().as(TestUser.of("ada").claim("tenant", "acme"));
        TestResponse own = ada.withHeader("Host", "acme.shelf.app").get("/books");
        TestResponse other = ada.withHeader("Host", "globex.shelf.app").get("/books");
        assertEquals(200, own.status());
        assertEquals(403, other.status());
    }
}
```

## Coming from Spring Boot or NestJS

| Spring Boot or NestJS | Black Marlin |
| --- | --- |
| A `CurrentTenantIdentifierResolver` that parses `Host` | `Tenants.fromSubdomain("shelf.app")` |
| Checking the token's tenant against the host in a filter or guard | `.orClaim("tenant")` |
| A cache in front of the custom-domain table | `.customDomains(lookup)`, cached |
| `nestjs-tenancy` or request-scoped providers reading `req.hostname` | `Tenants.fromSubdomain(...)` |

## When it fails

No base domain in code or config stops the first request that needs a tenant:

```
Tenants come from subdomains, but no base domain is set. Name it in
  fromSubdomain("shelf.app") or in marlin.tenants.subdomain.base.
```

`orClaim` and the other refinements go after `fromSubdomain`:

```
orClaim(...) refines tenants from the host, so it goes after
  Tenants.fromSubdomain(...), as in
  Tenants.fromSubdomain("shelf.app").orClaim(...).
```

## Related pages

- [Entities: multi-tenancy](entities.md#multi-tenancy): `@TenantId`, `runAs` and
  `acrossTenants`.
- [Multi-tenant SaaS API](../recipes/multi-tenant-saas-api.md): a whole app, with tenants from a
  token claim.
- [CORS and security headers](../security/cors-and-headers.md): origins and wildcards.
- [Audit events](../security/audit-events.md): where `tenancy.*` events go.
