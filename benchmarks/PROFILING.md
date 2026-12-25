# Profiling Marlin

How to find where time and memory go, and how to show that a change helps. The rule from ADR 0046:
every speed-up lands with the benchmark or allocation test that shows it, and generated code stays
readable.

## 1. Pick the measurement

| Question | Tool |
| --- | --- |
| Did a change make a hot path faster or allocate less? | `benchmarks/jmh/run.sh --only <regex>`, before and after |
| Does a request allocate more than it used to? | `./gradlew :tests:engines:test --tests '*AllocationTest'` |
| Where does a request spend its time? | JFR or async-profiler on a JMH benchmark (below) |
| Is the whole app faster under load, or slower to start? | `benchmarks/engines/run.sh`, `benchmarks/frameworks/run.sh` |
| Is a data-path change faster? | `benchmarks/data/run.sh --only <operation>` |

Start with the smallest one that answers the question. A JMH benchmark of the code you changed
gives a clear answer in a minute; a whole-app run takes twenty and shows noise from everything else.

## 2. A quiet machine

Every `run.sh` checks the machine before it records anything: the load average, other busy
processes, thermal throttling, Low Power Mode and battery power on macOS, the CPU governor on
Linux. A failed check stops the run; `--force` records anyway and marks the report. Compare only
runs that passed the check, made on the same machine. The frameworks suite checks again before
each app and waits for the CPU to cool (`--cool <seconds>`, default 600), so every app starts on
the same machine; its "Machine per app" table says whether each one kept full speed.

Before a run: plug in a laptop, close the IDE and browser, wait for Spotlight or other indexing to
finish, and let the machine cool down after a build.

## 3. JMH

```bash
benchmarks/jmh/run.sh --only Router      # one class
benchmarks/jmh/run.sh --only 'request'   # the request path, every scenario
benchmarks/jmh/run.sh --smoke            # checks the benchmarks compile and run; numbers mean nothing
```

Each result has two lines: `ns/op`, the average time, and `gc.alloc.rate.norm`, the bytes allocated
per operation. Allocation is the steadier number: it barely changes with load, so it's the first
thing to compare on a laptop.

To run the JMH binary yourself, with any JMH option:

```bash
./gradlew :benchmarks:jmh:installDist
benchmarks/jmh/build/install/jmh/bin/jmh RequestBenchmark -p scenario=post-json -f 1 -wi 3 -i 5 -prof gc
```

To add a benchmark, put a class in `benchmarks/jmh/src/main/java/dev/blackmarlin/bench/jmh`. Check
the answer once in `@Setup` (as `RequestBenchmark` does with the status), so a benchmark can't
measure a broken path, and return or consume what it computes so the JIT can't drop it.

## 4. Where the time goes: JFR

Java Flight Recorder ships with the JDK and costs little. On a JMH benchmark:

```bash
benchmarks/jmh/build/install/jmh/bin/jmh RequestBenchmark -p scenario=post-json -f 1 -wi 3 -i 5 \
  -prof jfr:dir=build/jfr
jfr view hot-methods build/jfr/*/profile.jfr
jfr view allocation-by-site build/jfr/*/profile.jfr
```

On the running benchmark app, under load from `oha`:

```bash
./gradlew :benchmarks:engines:installDist
JAVA_OPTS="-XX:StartFlightRecording=duration=60s,filename=build/engines.jfr,settings=profile" \
  benchmarks/engines/build/install/engines/bin/engines --marlin.server.port=18480 &
oha -z 60s -c 64 http://127.0.0.1:18480/json
jfr view hot-methods build/engines.jfr
```

Other useful views: `cpu-time-hot-methods`, `allocation-by-class`, `exception-by-site`
(exceptions used for control flow show up here), `contention-by-site` and `pinned-threads`
(virtual threads stuck on a monitor). `jfr view all-views <file>` prints every view, and JDK
Mission Control opens the file for browsing.

## 5. Flame graphs: async-profiler

[async-profiler](https://github.com/async-profiler/async-profiler) samples without the safepoint
bias of most Java profilers, and draws flame graphs. Install it (`brew install async-profiler` on
macOS), then through JMH:

```bash
benchmarks/jmh/build/install/jmh/bin/jmh RequestBenchmark -p scenario=json -f 1 -wi 3 -i 5 \
  -prof "async:libPath=$(brew --prefix async-profiler)/lib/libasyncProfiler.dylib;output=flamegraph;dir=build/async"
```

On Linux, use the `.so` from the release archive. Add `event=alloc` to draw where memory is
allocated instead of where time goes. In a flame graph, width is time (or bytes): look for wide
frames in Marlin's packages that the request doesn't need, such as parsing a header nobody reads,
building a string for a log line that's off, or copying a list that's only read.

## 6. Reading an allocation profile

Allocation drives GC work, and in a small container it drives the heap size too. For a request:

- the bytes per request from `AllocationTest` or `gc.alloc.rate.norm` say how much;
- `jfr view allocation-by-site` or an `event=alloc` flame graph says where;
- the usual suspects are per-request maps and lists that could be reused or sized, boxing in
  generic code, `String.format` and concatenation on paths that don't need text, lambdas capturing
  request state, `Optional` in tight loops, and exceptions created for control flow (their stack
  traces are expensive).

Some allocation is free: objects that never leave a method can be removed by the JIT's escape
analysis. That's why measurements come after a warm-up.

## 7. Proposing a speed-up

1. Show the problem: a JMH result or a profile, from a machine that passed the check.
2. Make the change, keeping generated code readable. If an optimisation makes it harder to follow,
   say why in a comment, with the measurement.
3. Show the result: the same benchmark before and after, and the allocation baseline if it moved.
   `AllocationTest` fails when a request allocates more than the baseline allows. If the growth is
   meant, record a new baseline and say why in the commit:

   ```bash
   MARLIN_ALLOCATION_RECORD=1 ./gradlew :tests:engines:test --tests '*AllocationTest'
   ```

   It rewrites the lines of the OS you run it on; CI checks the `linux.` lines, so for a Linux
   figure run it in a container (`eclipse-temurin:25`). When allocation drops, record the lower
   baseline too, so the gain is kept.
4. No numbers in the docs or README unless they come from a committed result in `benchmarks/`.
