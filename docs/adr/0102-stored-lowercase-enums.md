# 0102. Enums stored by lowercase name, for enums the app can't annotate

**Status:** Built · **Date:** 2027-01-02 · **Builds on:** [0030](0030-stored-enum-values.md)

## Context
ADR 0030 reads an enum's stored values from `@Stored` on each constant. That needs the enum's
source to import marlin-data. c-flow, the first app built on Black Marlin, keeps its state
machine in a domain module with no dependencies, and its tables store `waiting_human`, not
`WAITING_HUMAN`. The same happens with an enum from a library. Such an enum is stored by name, so
the app falls back to a `String` component and converts by hand.

A processor can't read constructor arguments (ADR 0030), so a `wire()` method the enum already
has can't be the source. The values have to come from somewhere the build can read.

## Decision
- `@StoredLowercase({ExecutionState.class, ...})` in marlin-data, on any class of the app (the
  entity or the module are natural places). Each named enum stores each constant's name in
  lowercase, with `Locale.ROOT`.
- It stays one stored form per enum: the declaration is about the enum, not a component, so every
  table, query parameter, `select()` condition and migration draft uses it. An enum named there
  that also has `@Stored` constants fails the build, naming both fixes.
- Everything else is ADR 0030's: the generated `<Enum>_Stored` (written in the app, next to the
  enum's package, as for library enums), the checks (two constants with the same lowercase name
  fail), and the schema check.
- Only lowercase. Other forms (kebab-case, explicit codes for another project's constants) wait
  until an app needs them; explicit codes would be positional or stringly keyed.

## Not doing
- Reading a method such as `wire()` or Jackson's `@JsonValue`: the build can't run it.
- Per-component forms, for the reasons in ADR 0030.

## Consequences
- c-flow's entities can use `ExecutionState` directly, and its domain module stays free of Black
  Marlin.
- The processor keeps the names it collects per compilation, since the stored-enum lookups are
  static and one Gradle daemon can compile several apps.

## As built
`dev.blackmarlin.data.StoredLowercase` (`@Retention(CLASS)`, on types). `MarlinProcessor`
collects it each round before repositories, through `StoredEnums.storeLowercase`, and writes each
enum's mapping as for `@Stored`. `StoredEnums.info` takes the compilation's environment to see
the declarations. Failing-build tests are in `StoredEnumsTest` (one stored form, names that
clash once lowercased); `tests/data` stores and queries an enum from a package with no Marlin
imports on Postgres, behind a check constraint that allows only the lowercase names.
