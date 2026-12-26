---
title: CORS and security headers
---

# CORS and security headers

What browsers are allowed to do with the API's responses: which other origins may read them,
and the headers every response carries.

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
