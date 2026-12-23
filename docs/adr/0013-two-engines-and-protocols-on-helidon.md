# 0013. Two engines; more protocols through Helidon

**Status:** accepted; engines built · **Date:** 2026-12-17 · Updates [0004](0004-jdk-engine-for-the-skeleton.md)

## Context
The JDK server (`com.sun.net.httpserver`) speaks HTTP/1.1 only and isn't built for heavy
production traffic. Apps will need TLS/mTLS, SSE, WebSockets, HTTP/2 and gRPC. Helidon 4
WebServer is built for virtual threads, which matches Marlin's blocking-handler model, and it
already implements all of those protocols.

## Decision
- Two first-party engines: `marlin-server-helidon` becomes the production default and
  `marlin-server-jdk` stays for tests, dev and tiny services. The `Engine` SPI stays internal.
- Marlin builds the programming model, not the protocols: `@Sse`, WebSocket gateways and
  `@GrpcService` with generated wiring, guards, interceptors, test support and `marlin g`
  generators. Each engine says which features it serves. Using a feature the engine can't serve
  fails the build with the fix, for example "run `marlin add helidon`".
- Order: Helidon engine plus a benchmark harness, TLS/mTLS on both engines, SSE on both,
  WebSocket gateways, HTTP/2 as a Helidon setting, then gRPC.
- SSE is built on both engines ([ADR 0064](0064-server-sent-events.md)), as an `EventStream`
  route parameter rather than an `@Sse` annotation.

| Feature | `marlin-server-jdk` | `marlin-server-helidon` |
| --- | --- | --- |
| HTTP/1.1, TLS/mTLS, SSE | Yes | Yes |
| WebSocket, HTTP/2, gRPC | No | Yes |

## Deferred: Marlin's own protocol stack
Writing our own server is possible later. The vision's non-goal ("no HTTP parser or TLS stack of
our own") stays in force until this is revisited. Rough effort for one experienced engineer:

| Piece | Effort |
| --- | --- |
| HTTP/1.1 server (parsing, keep-alive, chunking, limits, smuggling defences) | 2–3 weeks working, 2–3 months hardened |
| TLS/mTLS wiring over the JDK's crypto, ALPN | 1–2 weeks |
| SSE | Days |
| WebSocket (RFC 6455, passes the Autobahn suite) | 3–5 weeks |
| HTTP/2 (framing, flow control, HPACK, Rapid Reset/CONTINUATION defences, passes h2spec) | 3–6 months |
| gRPC (framing, trailers, deadlines, streaming, protobuf codegen) | 1–2 months after HTTP/2 |

The larger cost is ongoing: shipping fixes for each new protocol attack. Revisit only if
benchmarks show the engine is the bottleneck or Helidon blocks a feature Marlin needs.

## Consequences
- Production apps take a Helidon dependency (34 jars, about 3 MB); apps on the JDK engine stay
  dependency-free.
- Marlin uses Helidon 4.5.x. Helidon 27 is compiled for Java 27 and can't run on Marlin's Java 25
  baseline; move when the baseline does.
- With both engines on the classpath, the higher `Engine.priority()` wins (Helidon);
  `marlin.server.engine` overrides it. `tests/engines` runs one contract suite on every engine.
- Helidon spends most of its extra startup loading its own classes, which is what Java 25's AOT
  cache (JEP 483/514) targets. A `marlin build` option for it is a follow-up, measured in
  `benchmarks/engines` before anything is claimed.
- Protocol APIs are written once and tested against both engines where both support them.
- No performance comparison is published until `benchmarks/` measures it.
