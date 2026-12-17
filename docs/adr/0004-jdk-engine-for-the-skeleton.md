# 0004. JDK HTTP server for the skeleton

**Status:** accepted, updated by [0013](0013-two-engines-and-protocols-on-helidon.md) · **Date:** 2026-12-17

## Context
The v1 engine is chosen by a spike between Helidon WebServer and Netty. The skeleton needed an
engine now, with no third-party dependencies.

## Decision
`marlin-server-jdk` runs on `com.sun.net.httpserver` with one virtual thread per request behind
the internal `Engine` SPI. The spike's winner ships as a second engine module; the JDK engine
stays as a zero-dependency option for tests and tiny services.

## Consequences
- The whole skeleton builds without third-party runtime libraries.
- No HTTP/2, TLS tuning or backpressure until the v1 engine lands.
