# 0052. Response compression

**Status:** proposed · **Date:** 2026-12-22 · **Builds on:** [0013](0013-two-engines-and-protocols-on-helidon.md), [0044](0044-hardening-the-request-path.md)

## Context
Marlin sends every response uncompressed. Large JSON lists and HTML pages cost bandwidth, and
mobile clients on slow networks wait for them. NestJS documents the `compression` middleware and
says high-traffic sites should compress at the reverse proxy instead; Spring Boot has
`server.compression.enabled`, off by default.

Two things make the default matter. Compressing responses that mix a secret with text an
attacker controls lets the attacker guess the secret from response sizes (BREACH). And
compression costs CPU on every response, which a proxy or CDN may already be paying.

Helidon WebServer, the production engine, ships gzip and deflate content encoding. The JDK
engine has none, but the JDK has `GZIPOutputStream`.

## Decision
- **Off by default**, on with `marlin.server.compression.enabled: true`:

  ```yaml
  marlin:
    server:
      compression:
        enabled: true
        min-size: 1KB          # smaller bodies go out as they are
        types: [application/json, application/problem+json, text/html, text/plain, text/css, text/javascript, image/svg+xml]
  ```

- It compresses only when the request's `Accept-Encoding` allows gzip (or deflate), the body is
  at least `min-size`, and its type is listed. It never compresses:
  - already compressed types (images, video, archives, fonts) and `Range` responses;
  - server-sent events and other streamed bodies, whose chunks must leave as they're written;
  - responses that set a cookie, which is where secrets usually sit beside reflected input. A
    route can opt out with `@NoCompression` (on a controller or method) too.
- It adds `Vary: Accept-Encoding`, and ETags get the `W/` prefix when the body is compressed.
- Both engines behave the same: Helidon through its encoding support, the JDK engine through
  `GZIPOutputStream`. The engine contract tests in `tests/engines` cover it.
- **Requests:** a body with `Content-Encoding: gzip` is refused with 415 unless
  `marlin.server.compression.requests: true`. When on, the body limit applies to the
  decompressed size, so a small compressed body can't expand past it.
- **marlin-client** sends `Accept-Encoding: gzip` and decompresses, with the same size limit
  applied after decompressing.
- `marlin doctor` notes when compression is on in `prod` behind a proxy that compresses, if the
  deployment files show one.

## Phases
1. Responses on both engines, the settings, `@NoCompression`, the engine contract tests.
2. Request bodies and marlin-client.

## Not doing
- Brotli or zstd. The JDK has neither; they'd need a native library. Reconsider when one ships
  pure Java.
- gRPC message compression. gRPC negotiates its own; it can come with a gRPC settings change.

## Consequences
- Apps without a compressing proxy can turn it on with one setting.
- Off by default means nothing changes for existing apps, and nobody gets BREACH exposure
  without choosing it.
- The engines' contract suite grows; the benchmarks run without compression, so it doesn't
  change their numbers.
