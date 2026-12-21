# 0044. Hardening the request path: hostile input, server limits and fuzzing

**Status:** proposed · **Date:** 2026-12-21 · **Builds on:** [0013](0013-two-engines-and-protocols-on-helidon.md), [0015](0015-security-deny-by-default.md)

## Context
A web framework sits on the open internet, and the usual doubt about a fast new one is that it's
fast because it skips HTTP's hard parts: malformed headers, chunked-encoding edge cases, request
smuggling, slow clients, bad UTF-8.

Marlin doesn't parse HTTP itself. New apps run on Helidon WebServer, which reads requests off the
socket; the JDK's built-in server is the other engine, meant for tests and tiny services. The
benchmarks compare Marlin on Helidon with Spring Boot on Tomcat and Quarkus on Vert.x. What we
can't yet show is that this holds up:

- Marlin parses some things above the socket itself: multipart bodies, `Range` headers, cookies,
  `Accept` and media types, query strings and path decoding, and `X-Forwarded-For` behind trusted
  proxies. That's about 1,300 lines in marlin-core, and none of it is fuzzed.
- `tests/engines` checks normal behaviour and the body limit (413, chunked bodies included), but
  sends no hostile input: no malformed request lines, no smuggling, no slow clients.
- Header size, request-line length, timeouts and connection limits are whatever each engine
  defaults to. The docs don't say what they are, and nothing checks them.
- The framework benchmark counts a response as OK by its status alone.

## Decision

### Hostile input, for every engine
`tests/engines` gains a suite that every engine must pass. It opens raw sockets and sends:

- malformed request lines, unknown methods, invalid characters in header names and values,
  obsolete line folding, and a header block with no end;
- `Content-Length` together with `Transfer-Encoding: chunked`, two different `Content-Length`
  headers, and malformed or enormous chunk sizes;
- request lines and headers over the limits below;
- invalid UTF-8 and encoded slashes and dots in paths;
- slow-loris clients that send headers or a body a byte at a time, and many idle connections.

Each must end with a 400, 408, 413, 414 or 431, or a closed connection. Afterwards the server
answers a normal request, and memory has returned to where it was. A failure in an engine is
fixed in Marlin where it can be, and reported upstream where it can't.

### The server's limits are settings
| Setting | What it limits |
| --- | --- |
| `marlin.server.max-request-line` | the method, path and query |
| `marlin.server.max-header-size` | all request headers together |
| `marlin.server.header-timeout` | the time to receive the headers, against slow clients |
| `marlin.server.idle-timeout` | how long a keep-alive connection waits for its next request |
| `marlin.server.max-connections` | open connections |

`marlin.server.max-body-size` stays as it is. Each engine applies them: Helidon through its
configuration, the JDK server through its `sun.net.httpserver.*` properties. A setting an engine
can't apply is listed at startup, and the engine is fixed or the limit is enforced in Marlin.
Defaults follow Tomcat's and Jetty's, unless the engine's are stricter, and the servers guide
lists them. A refused request is logged once with the setting that refused it, so the fix is
named.

### Marlin's own parsers are fuzzed
Jazzer (fuzz tests written as JUnit tests) covers the multipart parser, `Range`, cookies, media
types, query and path decoding, forwarded headers, and JSON error reporting. A short run is part
of every CI build; a longer one runs nightly. Any crash, hang or unbounded allocation it finds is
fixed with a regression test.

### The JDK engine in production
The JDK server is fine for tests and small tools, but it isn't hardened like Helidon. In the `prod`
profile an app on it logs a warning at startup that names `marlin-server-helidon`, and
`marlin.server.jdk-in-production: true` to silence it for a tool that knowingly runs that way.

### Benchmarks check the answers
`benchmarks/frameworks` checks each app's response bodies and headers, not just status codes,
before it measures. Its README lists what each app does per request: security headers, request
IDs, validation. The results then show which work each framework did.

### Outside checks before 1.0
- Dependabot, or an equivalent, for Helidon, Jackson and the other dependencies.
- An OpenSSF Scorecard for the repository.
- An independent review of the request path before 1.0. `SECURITY.md` already takes private
  reports.

### Speed
The suite and the fuzzing run in CI, not in apps. The limits are checks Helidon already makes; the
settings choose their values. A fix the fuzzing finds is measured with `benchmarks/` before and
after, and a fix that costs speed on a common path is merged with those numbers. No hardening
claim goes in the docs until the suite and fuzzing it rests on are built.

## Phases
1. The hostile-input suite and the limits as settings, on both engines.
2. Fuzzing in CI and nightly; the JDK-engine warning in `prod`.
3. Benchmarks that check answers; dependency updates and the Scorecard; the review before 1.0.

## Consequences
- "Fast because it cuts corners" can be answered with a test suite anyone can run.
- Apps that send very large headers (big cookies, long tokens) may need to raise
  `max-header-size`; the 431 and its log line say so.
- The CI build gets longer by the short fuzz run; the long runs are nightly.
- The performance programme (ADR 0046) builds on this: it measures a request path that has been
  hardened first.
