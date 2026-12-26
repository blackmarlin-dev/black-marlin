# 0046. The performance programme: measure first, then the hot path, startup and the data path

**Status:** accepted, phases 1–3 built, phase 4 being built · **Date:** 2026-12-22 · **Builds on:** [0013](0013-two-engines-and-protocols-on-helidon.md), [0044](0044-hardening-the-request-path.md)

## Context
Marlin's design should make it fast and small: wiring generated at build time instead of
scanning and proxies, records and generated codecs instead of reflection, virtual threads, and
Helidon's server. The rule in `AGENTS.md` is that no performance claim is made until `benchmarks/`
measures it.

`benchmarks/` has three suites: `engines` (Helidon and JDK engines under load with `oha`), `data`
(the data path on Postgres) and `frameworks` (Marlin, Spring Boot, Quarkus, NestJS and FastAPI on
the same schema). They measure the whole app from outside. Two problems showed up:
- A run on a throttled machine produced numbers two to five times worse for every framework
  (results of 2026-12-20, left uncommitted), and nothing stopped it from being recorded.
- Whole-app numbers say *whether* something got slower, not *where*. There are no
  micro-benchmarks, no allocation measurements and no profiling guide.

The goal for 2027 is to improve speed and memory aggressively, with contributors. Contributors
need a way to prove a change helps without a lab. ADR 0044 hardens the request path first, so
this programme measures a path that's already safe.

## Decision

### 1. Measurement anyone can trust
- **A guard in every `run.sh`:** before recording, check that the machine isn't throttled (on
  macOS `pmset -g therm` and the load average; on Linux the CPU governor and load), that nothing
  else is busy, and print the JDK, CPU count and memory. A failed check refuses to write a result
  file unless `--force`, and a forced result is marked as such.
- **JMH micro-benchmarks** in `benchmarks/jmh` for the hot paths: routing, parameter binding and
  validation, the JSON writer and reader, the middleware and interceptor chain, generated codecs
  and row mapping. They run in CI in a short mode to catch breakage, and fully on demand.
- **Allocation per request as a test:** a test in `tests/engines` sends a fixed set of requests
  and measures bytes allocated per request with `ThreadMXBean.getThreadAllocatedBytes`. It fails
  when allocation grows past a recorded baseline by more than a margin, so regressions are seen in
  review rather than months later. The baseline file is updated in the commit that changes it,
  with the reason.
- **A profiling guide** for contributors: JFR recordings of a benchmark run, async-profiler flame
  graphs, and how to read allocation profiles; `benchmarks/README.md` links it.
- Results are committed with the environment they ran in. Claims in docs cite a committed result.

### 2. The hot path, led by the profiles
- Work found by profiling, not guessed: likely candidates are header and query parsing,
  per-request maps and lists, exception-based control flow, string building in logs that are
  off, and JSON writing straight to the output buffer. Each change lands with the JMH benchmark
  or allocation test that shows it.
- Readability stays a rule: generated code remains code a reader can follow. An optimisation that
  makes it unreadable needs a benchmark showing it's worth it, and a comment saying why.

### 3. Startup and memory
- **The JDK's AOT cache** (Java 25's ahead-of-time class loading, linking and method profiles):
  `marlin build` records a training run of the app's tests or a short smoke run, and the
  Dockerfile `marlin add docker` writes uses the cache. Measured on the `frameworks` suite's
  startup and first-request times.
- **Native image** (already available through `marlin add native`): a CI job builds and runs the
  example and the generated e2e app natively, so it keeps working; the `frameworks` suite gains
  a native Marlin entry.
- Memory: the suites record resident memory at idle and under load, and the guide covers heap
  sizing for small containers.

### 4. The data path
- Profile `benchmarks/data`: statement preparation and caching, row mapping without boxing,
  batch inserts, pool sizing for virtual threads, and the MongoDB codecs. The same rule: each
  change with its measurement.

## Phases
1. The guard, JMH, the allocation test, the profiling guide, a fresh full run of the three suites
   on a quiet machine.
2. The hot-path pass.
3. The AOT cache in `marlin build` and the Dockerfile; native in CI and in the suite.
4. The data path.

## Phase 1 as built
- **The guard** is `benchmarks/guard.sh`, sourced by every `run.sh` after the build and before
  the load. It waits up to 90 seconds for the 1-minute load average to fall below a quarter of
  the cores (at least 1.5) and for other processes to go quiet, since the build just before it
  stays busy for a minute in the averages. Then it fails on: a higher load; another process above
  25% of a core; on
  macOS, `CPU_Speed_Limit` or `CPU_Scheduler_Limit` below 100 or fewer available CPUs in `pmset
  -g therm`, Low Power Mode, or battery power; on Linux, a CPU governor other than `performance`.
  `--force` records anyway with a banner, and a second check after the load marks a run that
  slowed down by its end (heat, battery, Low Power Mode). Smoke runs skip it. Every report gets
  the same machine rows: CPU and cores, memory, OS, Java, and the check's outcome.
- **JMH** is `benchmarks/jmh`. `RequestBenchmark` sends one request through the whole pipeline
  with an engine that opens no socket (`InProcessEngine`, a normal `Engine` provider that keeps
  the dispatcher), so it measures Marlin's own work: seven scenarios, from plain text to a
  refused body and no route. `RouterBenchmark` looks among 20, 100 and 500 routes;
  `JsonBenchmark` writes and reads the request benchmark's records. Every run uses `-prof gc`,
  so each result has bytes allocated per operation. Row mapping stays in `benchmarks/data`,
  which already measures it against JDBC and JPA. CI runs `run.sh --smoke`.
- **The allocation test** is `tests/engines`' `AllocationTest`. It uses the same in-process
  engine (priority -100, so it's never picked unless named), warms each scenario 30,000 times,
  then measures `getCurrentThreadAllocatedBytes` over ten batches of 2,000 requests and keeps the
  lowest, since allocation only falls as the JIT finishes, which takes longer on a CI runner.
  The baseline has lines per OS (`linux.json=...`, `mac.json=...`): Linux allocated 0.3 to 9%
  more than macOS on the same JDK, so CI compares with Linux figures, recorded in an
  `eclipse-temurin:25` container with 2 CPUs, and a Mac with its own. Growth past 10%, and at
  least 256 bytes, fails with the command that records a new baseline. Repeated runs differed by
  up to about 6% on one scenario, from the JIT, hence the margin.
- **The guide** is `benchmarks/PROFILING.md`.
- **The first full run (2026-12-25)** is committed in each suite's `results/`. The machine check
  passed before every suite, but this laptop (an 8-core Intel i9 MacBook Pro) throttles under
  sustained load: by the end of JMH the CPU was held at 97%, after data at 70% and after
  frameworks at 54%. Only the engines run finished at full speed. The guard marked the other
  three, and the frameworks numbers in particular can't be compared, since the apps run one after
  another and the later ones met a slower CPU. Allocation figures don't depend on the clock, so
  JMH's still stand. Comparisons between frameworks need a machine that holds its clock for an
  hour, or the frameworks suite waiting for the CPU to cool before each app.
- **The cool-down before each app** (after the first run): the frameworks suite calls
  `guard_settle` before each app. It waits up to 600 seconds (`--cool`) for `pmset` to show full
  speed again and the load average to settle, then measures startup and load; `guard_part_end`
  checks again after the app's load. An app still throttled after the wait stops the run, or with
  `--force` goes on and marks the report naming the app. A "Machine per app" table shows each
  app's state, so a reader sees which apps compare. Busy processes aren't checked between apps,
  since the suite's own Postgres counts as one. The other suites run one program each and keep
  the single check after the load.
- **First finding, to be confirmed by a guarded run:** `Router.match` splits every route's path
  on every request, so a lookup allocates in proportion to the number of routes. It's the first
  candidate for phase 2.

## Phase 2 as built
- **Routing (2026-12-25).** `Router.match` compared the request with every route and split every
  route's path again on each request, so a lookup allocated about 630 bytes per route. Now:
  - routes without parameters are found in a map by path;
  - routes with parameters are split once, when added, and grouped by segment count and then
    by first segment, found by binary search without cutting the segment out of the path.
    A route with a literal first segment always beats one starting with a parameter, so that
    group is searched only when the first has no match;
  - nothing is allocated until a route matches; parameters go straight into an immutable map,
    which `Map.copyOf` in the context keeps as it is;
  - the duplicate check keys "method shape" in a map instead of a regex over every route per
    `add`, which was quadratic at startup.

  Behaviour is unchanged: the router tests added with it pass against the old router too.
  Measured with `benchmarks/jmh` (results `2026-12-25-0159` before, `2026-12-25-0821` after; both
  on the throttling laptop, so the times are indicative and the bytes exact):

  | Benchmark | Before | After |
  | --- | --- | --- |
  | Literal path among 500 routes | 148,888 ns, 317,128 B | 16 ns, 32 B |
  | No route among 500 | 137,360 ns, 317,688 B | 26 ns, 0 B |
  | Parameter path among 500 | 145,032 ns, 318,032 B | 930 ns, 96 B |
  | Request with a path parameter | 5,408 ns, 8,652 B | 3,754 ns, 5,080 B |
  | Request with no route (404) | 8,784 ns, 11,984 B | 5,433 ns, 5,652 B |

  The allocation baseline went down with it (mac path-param 9,280 → 5,680 B, not-found 14,248 →
  7,608 B). Parameter routes under the same first segment are still compared one by one: the
  benchmark puts 250 under 10 first segments, which is why that row grows with the route count.
  A tree over every segment would remove that; it waits for a profile that shows it matters.
- **Small costs on every request (2026-12-25)**, found with `jfr view allocation-by-site` on
  `RequestBenchmark`: the request ID came from `String.format("%08x")`; every GET's ETag called
  `MessageDigest.getInstance("SHA-256")`, a provider lookup and a reflective constructor, where
  cloning one digest does; and every context built an `EventChannels` (two concurrent maps) that
  the pipeline replaced at once. JMH `2026-12-25-0855` against `-0821`: about 520 to 710 bytes
  less per request in every scenario (plaintext 4,488 → 3,903 B, path parameter 5,080 → 4,443 B,
  404 5,652 → 5,059 B). Still to look at: `commit()` copies the response headers into a new map
  with a list per header, and `markBaseline()` copies them again before routing.
- **No copy of the headers before routing (2026-12-25).** `markBaseline()` copied every response
  header on every request, so an error handler could put back the ones global middleware set.
  Now each header changed after routing begins keeps its value before the first change, and
  `reset()`, which only errors need, replays those backwards. A request that changes one or two
  headers records just those. JMH `2026-12-25-0936` against `-0855`: about 240 to 300 bytes less
  per request in every scenario (plaintext 3,903 → 3,643 B). The test that a failed handler's
  changes are undone, including a header set again in another case, passes against the old copy
  too.
- **No copy of the headers to send (2026-12-25).** `commit()` built a new map with a one-item list
  per header for `Exchange.respond`, and the JDK engine copied each list again. The engine SPI now
  takes `ResponseHeaders`: a view over Marlin's own single-value headers plus the `Set-Cookie`
  lines, with `forEach`, `cookies()`, `get` and `toMap()` for tests. Compression edits the headers
  in place, since nothing reads them after `commit()`. Engines written against the old
  `respond(int, Map, byte[])` need the new signature. JMH `2026-12-25-0953` against `-0936`: 456
  to 624 bytes less per request (plaintext 3,643 → 3,047 B).

- **Request bodies read at their size (2026-12-25).** A JFR allocation profile of the `post-json`
  scenario put 99% of its bytes in `InputStream.readAllBytes`, which starts with a 16 KB buffer
  whatever the body's size: a 100-byte JSON body cost over 16 KB. `bodyBytes()` now reads the
  Content-Length's number of bytes into an array of that size, and bytes past it (a gzipped body
  unpacks to more) still, so nothing is cut off; without a Content-Length it grows from 1 KB.
- **JSON responses written as bytes (2026-12-25).** `ctx.json(...)` wrote the value to a String
  and encoded that as UTF-8, and bound a scoped value for every response so `@Mask` knew the
  JSON was going out. It now writes UTF-8 bytes straight from the value, through one immutable
  writer whose attribute tells `@Mask` the same. Parsing request bodies from bytes instead of a
  String was tried and dropped: Jackson's byte parser allocated as much as the String it saved.

  JMH `2026-12-25-1305` against `-0953`: `post-json` 21,821 → 6,261 B and `invalid-body` 23,955
  → 8,195 B per request (71% and 66% less); the other scenarios 140 to 230 bytes less
  (plaintext 3,047 → 2,907 B, json 3,091 → 2,931 B, path parameter 3,571 → 3,347 B).

  Across phase 2 so far, a plain-text request in process went from 5,228 to 2,907 bytes (44%
  less) and a 404 from 11,984 to 4,083 bytes (`-0159` against `-1305`).

## Phase 3 as built

- **The AOT cache, trained in the image (2026-12-25).** `--marlin.aot.train=true` (or
  `MARLIN_AOT_TRAIN=true`) is a training run for Java's AOT cache (JEP 483 and 515). The app wires,
  installs its features, starts on a free port on 127.0.0.1, answers 300 requests to
  `/health/live` and exits 0. It runs no startup tasks (migrations), no `onStart` and no one-off
  command. The Dockerfile `marlin add docker` writes runs it with `-XX:AOTCacheOutput=/app/app.aot`
  and starts the app with `-XX:AOTCache=/app/app.aot`.

  The plan put the training in `marlin build`. It moved to the image because a cache only works
  with the JDK, operating system and jars it was trained with: one trained on a Mac is no use in a
  Linux container, and a jar rebuilt after training makes Java warn and start without it.

  An image builds without production's settings or services, so training is forgiving. A
  `${VAR}` that isn't set reads as empty, a feature that still can't install is left out, and if
  the app's wiring still fails, training keeps the classes loaded so far and trains a bare app
  (the engine, router, pipeline and JSON) instead. It always exits 0, so the image builds.
  `hello-modules` under the prod profile stops at a required API-key hash and still writes a
  37 MB cache through the bare app, against 14 MB without the fallback.

  The cache is still used when the container's limits make the JVM choose another collector
  than the build did: checked with `--cpus=1 --memory=512m` and `-Xlog:aot`.

  The `frameworks` suite gains `marlin-aot`: the same app, trained the same way. In run
  `2026-12-25-1414` each app started at full speed (the guard checks before each): first response
  1,011 → 412 ms and first database response 1,247 → 637 ms, median of three starts; idle memory
  196 → 131 MB. The distribution grows by the 39 MB cache (15 → 54 MB). The CPU slowed during
  both apps' load, so that run's throughput and latency aren't compared.
- **The guard's silent exit (2026-12-25).** When no cool-down was needed, `guard_settle` ended the
  run with status 1 and no message: `$([ "$waited" -gt 0 ] && echo ...)` failed inside an
  assignment under `set -e`. Runs had only passed when the first app needed a cool-down.

- **Native images, checked in CI (2026-12-25).** Marlin had never been built natively; the CI job
  was switched off. Five things stood in the way:
  - **Logging.** The JDK sets up Marlin's `System.LoggerFinder` while native-image builds the
    image, and some JDK classes keep a logger in a static field. `marlin-logging` declares those
    classes initialized at build time. That's safe: they hold no settings, and a logger's level is
    looked up on first use.
  - **Helidon.** Its service registry loads its descriptors by name from `META-INF/helidon`. A
    new module, `marlin-native`, brings Helidon's GraalVM extension. Apps add it with
    `nativeImageCompileOnly`, so it's on the native-image classpath only and the JVM build, its
    distribution and its Docker image don't carry it.
  - **JSON.** Jackson reads records' components by reflection. The processor writes
    `META-INF/native-image/marlin/<package>/reachability-metadata.json` with every record, enum and
    sealed type in the API schemas (routes, services, clients, Kafka events) and the queue workers'
    payloads, by binary name. It's a list the processor already had, written at compile time; no
    scanning.
  - **Resources.** `application-<profile>.yml` and `META-INF/marlin` (the API metadata, the data
    catalogs, Swagger UI's files) are read by computed names. `marlin-core` lists them.
  - **The Gradle plugin.** GraalVM's plugin 0.10.6 breaks Gradle's configuration cache, which
    Marlin's builds use. `marlin add native` now uses 1.1.21 and adds `marlin-native`, and
    `marlin build --native` names the fix when it can't find `native-image`.

  `scripts/native-check.sh`, which CI's native job runs, builds hello-modules and a generated app
  (`new`, `g res`, `add native`) natively. It checks them over HTTP: JSON in and out, validation,
  malformed bodies, 401 and 404, the dev profile's docs and Dev UI, and the graceful stop.

  The `frameworks` suite gains `marlin-native`, the same app with marlin-data and Postgres, and
  `-Xmx512m` like the JVM apps. In run 2026-12-25-1550 (each app started at full speed), the native app answered its first
  request in 91 ms against 1,106 for the JVM and 456 with the AOT cache, and its first database
  query in 168 ms against 1,350 and 699. It idled at 37 MB against 196 and 131, and peaked at 194 MB
  under load against 559 and 740. The binary is 58 MB with no JDK beside it. The CPU was held back
  before each app's load ended, so that run's requests per second don't count; throughput waits for
  a run at full speed. On macOS, the first start of a new binary also waits about a second while
  the system scans it, so the suite's median of three starts is what to read.

## Phase 4 as built

Every run here was forced: the machine was busy, so times are noise. The bytes allocated per
operation (`--prof gc`) don't depend on load, and those are the numbers given. A quiet run of
both suites will give the times.

- **`--prof` and `--mongo` (2026-12-25, 2026-12-26).** `benchmarks/data/run.sh --prof gc` adds the
  bytes each operation allocates; `--prof "jfr:dir=...;configName=profile"` records a JFR file
  whose allocation samples show where they come from. `--mongo` runs a second suite: marlin-mongo's
  generated repository and codec against the MongoDB driver with `org.bson.Document` by hand, on
  findById, newest50, insertOne, insertBatch1000 and an update with a version check. marlin-mongo
  has no keyset paging, so that operation is left out.
- **Untyped parameters cost Postgres a round trip (2026-12-25).** A parameter without a type (a
  Java null, JSON sent as `OTHER`, a `java.sql.Timestamp`) makes pgjdbc describe the statement.
  From then on, each run of that statement on that connection sends an extra `Sync` and waits for
  it (`QueryExecutorImpl.flushIfDeadlockRisk`). Postgres' own bind and execute times were the same
  either way: the cost is the round trip. Generated repositories send each nullable column's null
  with the type pgjdbc gives that Java type, and `Db` sends JSON as `jsonb` and null arrays typed.
  `Sql.typed(value, "uuid")` does the same in hand-written SQL. Typing the null as `unknown`
  doesn't work: pgjdbc refuses to change a parameter's type away from it. `tests/data` counts the
  round trips: 20 for 10 updates and 10 inserts, 40 before.
- **No null for `@CreatedAt` (2026-12-25).** Inserts wrote `coalesce(?, now())` and bound a null
  when the row had no time, which paid the round trip above. A row without one gets `now()` in the
  SQL. A row that brings its own binds it.
- **Batch inserts (2026-12-25).** `insertAll` flattens rows into one presized array, and the
  generated code fills each row's values into a presized array. insertBatch1000 1,923,823 →
  1,816,638 B; JDBC by hand on `Db` 1,729,873.
- **Row mapping already matched JDBC (2026-12-26).** newest50 38,760 B against 38,736; findById the
  same. Generated mappers box nothing: they read primitives with `getLong` and `getInt`, and a
  nullable column into the wrapper type the record declares. Reading columns by name costs
  nothing measurable. Most of each row's allocation is in pgjdbc: a `BigDecimal` from `numeric`,
  six objects per `timestamptz`. Both stacks pay it.
- **Keyset pages (2026-12-26).** `Select` builds its SQL with loops and a `StringBuilder` instead of
  streams and joiners, and hashes the cursor's fingerprint without building its text. Cursors
  handed out earlier still decode. keysetTwoPages 89,105 → 87,201 B; JDBC 78,393. The rest of the
  gap is deliberate, about 1 KB for each of:
  - a 51st row, read to know whether there's a next page;
  - the copy `Slice` makes of its rows;
  - the cursor holding its timestamp as text.
- **MongoDB lists sorted by more than they asked for (2026-12-26).** `select().orderBy()` added
  `_id` to every sort. An index built for the requested sort can't serve that, so MongoDB read and
  sorted every match. `explain()` for the 50 newest of 25,000 PAID orders: 25,000 documents
  examined, 50 without `_id`. The first `--mongo` run showed newest50 at 29.8 ms against 0.66 ms by
  hand. Lists now sort by exactly the keys asked for. Pages keep `_id` as their tie-breaker, in
  the last key's direction, so an `@Index` ending in `"id desc"` serves them.
- **MongoDB updates in one round trip (2026-12-26).** `update` read the stored document before
  replacing it. Now the write does that work:
  - the filter holds the version on the caller's record and the tenant;
  - documents with `@CreatedAt` or `@CreatedBy` are replaced through an update pipeline that keeps
    those fields as stored. The new document goes in under `$literal`, so text like `"$status"`
    stays text.
  - A miss reads once, to answer 404 or 409.

  updateWithVersion 68,293 → 50,109 B. The driver by hand, which doesn't read the document back,
  takes 37,169.
- **MongoDB per-document overhead (2026-12-26).** Each write found its `@CreatedAt`, `@Version` and
  other fields with a stream over the document's fields, several times per document. Each read
  built a map of references, even for documents without `@Ref`. Now:
  - a lookup table, filled once, finds the fields;
  - documents without references map straight to the record.

  | Operation | Before | After | Driver by hand |
  | --- | --- | --- | --- |
  | insertBatch1000 | 3,686,878 B | 2,494,890 B | 2,314,520 B |
  | findById | 24,911 B | 21,869 B | 21,925 B |

- **Still to do.** Pool sizing for virtual threads needs concurrent load on a quiet machine, as do
  quiet full runs of both suites.

## Not doing
- Claims before measurements, or comparisons on machines that failed the guard.
- Rewriting Helidon's HTTP parsing: Marlin builds on it (ADR 0013); problems found there go
  upstream.
- Trading the no-reflection, readable-generated-code rules for speed.

## Consequences
- Every performance statement can be checked by anyone with the repository and a quiet machine.
- CI gets a little longer (short JMH mode, the allocation test, a native build job).
- Contributors get a clear way to propose a speed-up: a benchmark, a profile, a change.
