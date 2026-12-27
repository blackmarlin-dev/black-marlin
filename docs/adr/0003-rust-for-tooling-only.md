# 0003. Rust for tooling, Java for the runtime

**Status:** Principle · **Date:** 2026-12-06

## Context
The project wants Rust where it brings a measurable advantage, without making the framework
harder to build, ship or contribute to.

## Decision
The `marlin` CLI is written in Rust: one self-contained binary that starts instantly and needs no
JDK for `marlin new`. It reads `marlin-metadata.json` instead of loading Java classes. The runtime
is pure Java. After 1.0, an optional Rust module called through the FFM API, with a pure-Java
fallback, is considered only when profiling shows a bottleneck the JVM can't solve.

## Consequences
- CLI contributors need Rust; framework contributors need Java.
- Templates are plain files compiled into the binary, readable by both sides.
- Safe Java edits use structural text edits now; tree-sitter's Java grammar is the next step.
