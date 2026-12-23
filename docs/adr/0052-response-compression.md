# 0052. Response compression

**Status:** accepted; built · **Date:** 2026-12-22 · **Builds on:** [0013](0013-two-engines-and-protocols-on-helidon.md), [0044](0044-hardening-the-request-path.md)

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

### Phase 1 as built (2026-12-23)
- `marlin.server.compression.enabled`, `min-size` (1KB) and `types` (the list above plus
  `application/javascript`), read once when the pipeline is built.
- **Changed from the decision:** compression happens in core, in `DefaultContext.commit()`, with
  `GZIPOutputStream`, before the body reaches the engine, rather than through Helidon's encoding
  support. Helidon ships only its encoding API, with no gzip provider on the classpath, and one
  place means both engines behave the same by construction. `tests/engines` checks both.
- **Gzip only.** Deflate is left out: clients disagree on whether it means zlib or raw deflate.
- A body is compressed only when the result is smaller. `Vary: Accept-Encoding` is added (or
  appended) whenever the answer depends on it, including when this client didn't accept gzip.
  `206` answers, empty bodies and bodies that already have a `Content-Encoding` go out as they are.
- `@NoCompression` (a route method or a `@Controller`) makes the generated route call
  `ctx.noCompression()`, which a handler can also call for one response. Build errors: on a class
  that isn't a `@Controller`, or a method that isn't a route.
- Streamed bodies never pass through it, so files, `Range` answers and (when they arrive)
  server-sent events are unchanged.
- `marlin doctor`'s note about a compressing proxy moves to phase 2.

### Phase 2 as built (2026-12-23)
- `marlin.server.compression.requests` (off), separate from `enabled`. A gzip (or `x-gzip`) body
  is unpacked in `DefaultContext.bodyStream`, under the `LimitedInputStream`, so
  `max-body-size` counts unpacked bytes; a declared `Content-Length` past the limit is still
  refused before reading. Off, it answers 415 naming the setting; other codings answer 415; a
  body that isn't gzip answers 400.
- Helidon refuses a request with `Content-Encoding` itself when it has no decoder, and turning off
  its header validation would undo ADR 0044. The Helidon engine registers a pass-through
  `ContentEncoding` (gzip, x-gzip, deflate, br, zstd, compress) with a no-op decoder and no
  encoder, so those bodies reach Marlin as sent and both engines answer alike.
- marlin-client sends `Accept-Encoding: gzip` unless the call sets its own, and unpacks gzipped
  answers (buffered and streamed), dropping `Content-Encoding` and `Content-Length`; `maxBody`
  counts unpacked bytes; a body that isn't gzip fails with `BadBody`. `StubServer.replyBytes`
  was added for tests.
- `marlin doctor` warns when `marlin.server.compression.enabled` is on for prod and a deployment
  file (outside `src` and build folders, three levels deep) turns on nginx's `gzip`, Caddy's
  `encode` or Traefik's `compress`.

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
