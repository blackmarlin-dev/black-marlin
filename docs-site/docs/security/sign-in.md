---
title: "Authentication: JWT and API keys"
sidebar_label: Authentication
---

# Authentication: JWT and API keys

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
