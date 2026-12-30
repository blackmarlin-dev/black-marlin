---
title: "Authentication: JWT and API keys"
sidebar_label: Authentication
---

# Authentication: JWT and API keys

An `Authenticator` provider recognises callers. `marlin add security` adds `marlin-security`
and an `auth/AuthModule` that provides a `JwtAuthenticator` from config:

```java
package com.example.shelf.auth;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.security.JwtAuthenticator;

@Module
public final class AuthModule {

    /**
     * Set one of these in application.yml or .env:
     * auth.jwt-secret (JWT_SECRET) for HS256 tokens this app signs, or auth.issuer-uri
     * (AUTH_ISSUER_URI) and auth.audience (AUTH_AUDIENCE) for tokens from an OIDC identity
     * provider such as Auth0, Keycloak, Entra ID, Cognito or Okta.
     */
    @Provides
    static JwtAuthenticator jwt(Config config) {
        return JwtAuthenticator.builder().fromConfig(config, "auth").build();
    }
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
another way.

### Roles, permissions and scopes

Roles come from the `roles` claim and permissions from `permissions`, each a JSON list or a
space-separated string. Identity providers put them elsewhere, so both are settings:

```yaml
auth:
  issuer-uri: https://id.acme.dev/realms/shop
  audience: orders
  # Keycloak: realm roles and this API's client roles, merged
  roles-claim: realm_access.roles, resource_access.orders.roles
  # OAuth scopes as permissions, for service tokens
  permissions-claim: scope
```

- A dotted name reads a nested claim, as Keycloak issues them. A claim whose whole name has
  dots, such as Auth0's `https://acme.dev/roles`, is found by its name first.
- Several claims, separated by commas, are merged.
- With `permissions-claim: scope`, each OAuth scope is a permission, so
  `@Permission("invoices:write")` accepts a service token that has that scope.

In code, the same settings are `rolesClaim(...)` and `permissionsClaim(...)` on the builder.

### Checking a workspace's settings

In a workspace, each app's `auth.audience` and each caller's `marlin.clients.<name>.oauth2`
scopes have to agree. `marlin identity check` reads them all, with each app's access map, and
fails when:

- a caller asks for a scope that no route of its target checks, a typo or a stale scope;
- a caller asks for an audience its target doesn't accept, so every call would get 401;
- two apps accept the same audience, so a token meant for one is accepted by the other.

```text
1 problem in the OAuth settings of 2 apps:
  - orders asks for scope invoices:wirte to call billing, but no route of
    billing checks it. Did you mean invoices:write? Fix
    marlin.clients.billing.oauth2.scope in orders.
```

It checks the base config and each profile, and exits 1 when it finds a problem, so it can run
in CI next to `marlin security diff`. Build the apps first, so their access maps are current.

## API keys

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
from marlin-accounts keeps them in a table (see [Accounts and passwords](accounts.md#accounts-and-passwords)).
Passing a key where a hash is expected fails at startup.

## Your own authenticator

Implement `Authenticator` and add it to a module's providers. Return empty when the request has
no credential of your kind, so other authenticators can try; throw a 401 when it has one that's
wrong:

```java
@Injectable
public class DeviceAuthenticator implements Authenticator {

    private final DeviceTokens devices;   // your own lookup of device tokens

    public DeviceAuthenticator(DeviceTokens devices) {
        this.devices = devices;
    }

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

## Testing

Tests don't need tokens: `client.as(TestUser.of("ada").roles("ADMIN"))` signs the test client in,
and `@WithUser` does it for a test or a class. See [In tests](overview.md#in-tests).

To test an authenticator of your own, send what it reads:

```java
assertEquals(200, client.withHeader("X-Device-Token", knownToken).get("/devices/me").status());
assertEquals(401, client.withHeader("X-Device-Token", "unknown").get("/devices/me").status());
```

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `spring.security.oauth2.resourceserver.jwt.issuer-uri` | `passport-jwt` with `jwks-rsa` | `auth.issuer-uri` and `auth.audience` |
| `jwk-set-uri` | `jwksUri` in `jwks-rsa` | `auth.jwks-uri` |
| A `JwtAuthenticationConverter` for roles | Code in the strategy's `validate` | `auth.roles-claim`, `auth.permissions-claim` |
| A custom `AuthenticationProvider` or filter | A custom Passport strategy | An `Authenticator` provider |

## When it fails

**No key source.** The authenticator doesn't start without one:

```text
IllegalStateException: JwtAuthenticator needs a key source: issuerUri(...) for tokens from
  an OIDC identity provider, jwksUri(...) or publicKey(...), or secret(...) for HS256
  tokens this app issues. In config: auth.issuer-uri or auth.jwt-secret.
```

**A secret that's too short:**

```text
IllegalStateException: JwtAuthenticator needs a secret of at least 32 characters. Set it
  from config, for example auth.jwt-secret: ${JWT_SECRET}, and put a long random value in
  .env.
```

**A rejected token** answers 401 with the reason in the problem's `detail`, such as an expired
token or one for another audience. The 401 for a request with no credentials lists every way to
sign in the app accepts:

```text
Sign in first: send an Authorization: Bearer <token> header, sign in for a session cookie or
send an X-Api-Key header.
```

## Related pages

- [Authorization](access-rules.md): what a signed-in caller may call
- [Accounts and sessions](accounts.md): tokens and sessions for users in your own database
- [OAuth2 and OIDC sign-in](social-sign-in.md): users signing in with Google or GitHub
- [Firebase Auth, App Check and Cloud Messaging](firebase.md): callers signing in with Firebase ID tokens
- [Secrets](../overview/configuration.md#secrets): keeping `auth.jwt-secret` out of git
