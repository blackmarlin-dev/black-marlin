# 0007. Jackson 3 for JSON, SnakeYAML Engine for config

**Status:** accepted · **Date:** 2026-12-17

## Decision
`marlin-core` uses Jackson 3 (`tools.jackson`) for JSON and SnakeYAML Engine (YAML 1.2) for
`application*.yml`. Both sit behind Marlin's own entry points (`Json` and `Config`), which keep
their signatures. Jackson is an `api` dependency so apps can put Jackson annotations on DTOs;
SnakeYAML Engine is `implementation` because apps only see the flattened `Config`.

Defaults: unknown properties ignored, enums matched case-insensitively, `null` for a primitive is
"required", duplicate keys rejected, java.time written as ISO-8601 strings, record components kept
in declaration order. Config values keep their text as written (`1.10` stays `"1.10"`).

## Why
The vision rules out writing our own JSON parser, and the 0.x placeholders had already shipped a
bug (java.time values could be written but not read). Jackson is what Java teams already know and
annotate with. Jackson 3 rather than 2: built-in java.time and `Optional` support, unchecked
exceptions, and it's the line new work lands on. SnakeYAML Engine follows YAML 1.2, so `yes`,
`no` and `on` stay strings.

## Consequences
- Jackson reads records reflectively. Native image needs reachability metadata until the planned
  compile-time codecs replace reflection on the hot path.
- Apps that also use Jackson 2 libraries get both on the classpath. They use different packages,
  so they don't conflict.
- Error messages are Marlin's, built from Jackson's path information, so they name the field and
  the fix rather than Jackson internals.
