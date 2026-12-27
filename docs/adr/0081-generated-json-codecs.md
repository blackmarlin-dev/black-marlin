# 0081. Generated JSON codecs for request and response records

**Status:** Proposed, after launch · **Date:** 2026-12-27 · **Builds on:** [0007](0007-jackson-3-and-snakeyaml-engine.md), [0046](0046-performance-programme.md)

## Context
Marlin reads request bodies and writes responses with Jackson 3 (ADR 0007), configured by core's
`Json`: `@Mask` on what leaves the app, Marlin's error messages for bad bodies, and the settings
apps rely on. Jackson finds a record's properties at runtime and keeps them cached.

`benchmarks/jmh`'s `JsonLibrariesBenchmark` writes and reads the same records with four
implementations: Marlin's `Json`, plain Jackson, a hand-written Jackson streaming codec and
DSL-JSON 2.1 with its compiled converters. Each write is checked to give the same bytes and each
read the same records.

**Reads, clean runs** (`results/2026-12-27-0757` and `-0820`, the machine at full speed
throughout), time per operation:

| | Marlin | Jackson | Jackson streaming | DSL-JSON |
| --- | --- | --- | --- | --- |
| A request body (`CreateOrder`, 2 lines) | 1,369 ns | 1,391 ns | 670 ns | 208 ns |
| 500 orders | 267 µs | 257 µs | 141 µs | 63 µs |
| Bytes allocated, 500 orders | 346 KB | 239 KB | 91 KB | 57 KB |

**Writes.** On this laptop every write run ended throttled (the CPU held at 62 to 97%), even one
method at a time after 10-minute cool-downs, so their times aren't recorded as results. The two
attempts agreed: DSL-JSON wrote one order about 7 times faster, 20 orders about 1.7 times and 500
orders about 3.5 times faster than Marlin. DSL-JSON ran last in each attempt, at the slowest
clock, so throttling can only understate its lead. Allocation doesn't depend on the clock: 88
bytes against 592 for one order, 49 KB against 127 KB for 500.

What else the measurements show:
- **Marlin's settings cost nothing on a small read,** but reading 500 orders allocates 45% more
  than plain Jackson. That can be fixed whatever is decided here.
- **A Jackson streaming codec gets about 60% of DSL-JSON's gain** on reads, and little on writes.
- **DSL-JSON's errors can't be shown to clients.** For `"quantity": "two"` it reports
  `Character t is neither a decimal digit number ... at position: 51, following:
  u":"A-1","quantity":`. It gives a byte position and quotes the body, and names no field.
  Marlin answers `lines[0].quantity must be a number; got "two"`, which a form can show.

None of this measures a whole request. JSON is part of a request's time, and the request
benchmarks will say how large a part before anything changes.

## Decision
Proposed for after launch, in phases, each gated on measurements:

1. **Fix the read allocation** in Marlin's `Json` settings, keeping Jackson. Measured with
   `JsonLibrariesBenchmark` and `RequestBenchmark`.
2. **Generated codecs.** The processor already reads every `@Body` and returned record. It writes
   a codec for each, as plain Java beside the wiring:
   - The codec writes and reads with DSL-JSON's `JsonWriter` and `JsonReader` primitives. It
     follows Marlin's rules: `@Mask` on output, stored enum codes, `@Json` columns, Optional and
     the date formats Jackson writes today.
   - Records are registered by the generated wiring, so no `@CompiledJson` or reflection is
     needed in app code.
   - **Errors keep their wording.** When a generated read fails, the same bytes are read again
     with Jackson, which gives today's message with the field path. Errors are rare, so the
     second read doesn't matter for speed, and DSL-JSON's message never reaches a client.
   - Types without a codec (maps, `Object`, library types) stay on Jackson.
3. **Switch the default** only when a run on dedicated hardware, with the method published,
   shows a request-level gain (AGENTS.md). `marlin.json.codecs: generated | jackson` keeps the
   choice.

Each phase must produce the same bytes as Jackson for every record in the test suites. A
property test compares the two codecs on generated records.

## Not doing
- Dropping Jackson. It stays for error messages and for types without a codec.
- Replacing Jackson with DSL-JSON's runtime reflection mode, which would give up both the speed
  and the rule against reflection in wiring.
- Claiming numbers from this laptop anywhere but this ADR and `benchmarks/`.

## Consequences
- A second JSON path to keep exact: the byte-for-byte comparison is what makes it safe.
- `marlin-core` gains a dependency on DSL-JSON's runtime (a single jar with no dependencies),
  or the codecs use a small writer of Marlin's own; phase 2 decides by measuring both.
