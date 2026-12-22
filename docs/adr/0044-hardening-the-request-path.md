# 0044. Hardening the request path: hostile input, server limits and fuzzing

**Status:** accepted; built, except the outside review before 1.0 · **Date:** 2026-12-21 · **Builds on:** [0013](0013-two-engines-and-protocols-on-helidon.md), [0015](0015-security-deny-by-default.md)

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

Each must end with a refusal (400, 405, 408, 413, 414, 431, 501 or 505) or a closed connection,
never a 2xx, a 404 or a 500; slow clients are cut off near their timeout; and afterwards the server
answers a normal request. A failure in an engine is
fixed in Marlin where it can be, and reported upstream where it can't.

### The server's limits are settings
| Setting | What it limits |
| --- | --- |
| `marlin.server.max-request-line` | the method, path and query |
| `marlin.server.max-header-size` | all request headers together |
| `marlin.server.header-timeout` | the time to receive the headers, against slow clients |
| `marlin.server.read-timeout` | the longest pause while a request body arrives (added in phase 1) |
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

### What phase 1 found (2026-12-22)
The suite (`tests/engines/.../HostileInputContract`) runs 11 cases on each engine. Smuggling was
already refused by both engines, and no smuggled request reached a handler. It found:

- **Paths were decoded twice.** The pipeline decoded the path, then the router decoded each
  parameter again, so `/files/..%252F..%252Fetc` reached a handler as `../../etc`, and
  `/files/100%25` answered 500. Paths are now decoded once, strictly: characters that must be
  escaped, malformed escapes, escapes that aren't UTF-8, an encoded NUL, slash or backslash, and
  `.` or `..` segments are refused with 400.
- **A malformed chunk answered 500**, and so did a malformed escape in a query string. Body read
  errors are now 400, query and form escapes too.
- **`Content-Length: +3` was accepted** by the JDK engine and by Marlin's own parsing. A
  Content-Length is now digits only.
- **No engine had a deadline for headers, or for a body that stops arriving.** A client sending a
  byte every 100 ms was served after 8.5 seconds. Helidon's socket read timeout isn't applied to
  server connections, and its idle check doesn't interrupt a connection mid-headers. Marlin now
  aborts Helidon connections whose headers take longer than `header-timeout` (from Helidon's
  prologue and headers events), and sets the JDK server's `maxReqTime`. A body that stops is ended
  by a sweeper that interrupts the reading virtual thread, which closes the socket, on both
  engines; that's `read-timeout`, a sixth setting.
- **Adding an HTTP/1 configuration to Helidon added a second HTTP/1 provider**, and with two
  providers Helidon waits for a new connection's first bytes, with no time limit, to choose one.
  The engine now turns off Helidon's protocol discovery and adds exactly the protocols it serves;
  marlin-grpc adds HTTP/2 and gRPC. On a port that serves HTTP and gRPC together the wait remains,
  bounded by `max-connections`; startup says so, and gRPC on its own port (`marlin.grpc.port`)
  avoids it. To report upstream.
- **Helidon answers oversized headers with 400** and tells its direct handlers nothing about why.
  Its cap now sits at twice `max-header-size`, and the engine answers 431 itself below that.
- **The JDK server reads its limits once per JVM**, from system properties. The engine sets them
  from the first app's settings and warns when a later app in the same JVM asks for others.

### Phase 2 as built (2026-12-22)
`tests/fuzz` holds Jazzer fuzz tests for eight targets: path decoding, `Range`, multipart, query
strings, cookies, media types, `X-Forwarded-For` behind trusted proxies, and reading request
bodies as JSON. Each states what may come out (a 4xx the client caused, or a result with a stated
property such as "no `..` segment" or "the client address came from the request"); any other
exception, a hang or an OutOfMemoryError (the tests run with a 1 GB heap) is a finding.

- `./gradlew build` replays the saved inputs under `tests/fuzz/src/test/resources`.
- `scripts/fuzz.sh [duration] [target]` fuzzes one target at a time, as Jazzer requires. CI runs it
  for 30 seconds per target on every push; `fuzz-nightly.yml` runs each target for 20 minutes in
  parallel and keeps failing inputs as artifacts.
- The first runs, 30 seconds and then 3 minutes per target, found nothing. The parsing bugs phase 1
  found were fixed before the fuzzers existed, so this is a floor, not a claim.

In the `prod` profile, an app on the JDK engine logs a warning that names
`marlin-server-helidon`, unless `marlin.server.jdk-in-production: true`.

### Phase 3 as built (2026-12-22)
- `benchmarks/frameworks/run.sh` checks content types as well as bodies, checks every app again
  after its load, and lists in each report the headers every app adds to `/json`. The first smoke
  run shows why: Marlin answers with eight (security headers, a request ID and its API
  fingerprint), the Spring Boot app with none, so a report says who did which work.
- `.github/dependabot.yml` updates the Gradle, Cargo, docs and Actions dependencies weekly, minor
  and patch updates grouped. The benchmark apps keep their pinned versions.
- `.github/workflows/scorecard.yml` runs the OpenSSF Scorecard on each push to main and weekly,
  publishes it and uploads it to code scanning.
- The independent review of the request path is for before 1.0, by someone outside the project.

## Phases
1. The hostile-input suite and the limits as settings, on both engines. Built 2026-12-22.
2. Fuzzing in CI and nightly; the JDK-engine warning in `prod`. Built 2026-12-22.
3. Benchmarks that check answers; dependency updates and the Scorecard; the review before 1.0.
   Built 2026-12-22, except the review.

## Consequences
- "Fast because it cuts corners" can be answered with a test suite anyone can run.
- Apps that send very large headers (big cookies, long tokens) may need to raise
  `max-header-size`; the 431 and its log line say so.
- The CI build gets longer by the short fuzz run; the long runs are nightly.
- The performance programme (ADR 0046) builds on this: it measures a request path that has been
  hardened first.
