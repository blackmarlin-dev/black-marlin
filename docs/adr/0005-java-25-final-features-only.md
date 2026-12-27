# 0005. Java 25, final features only

**Status:** Principle · **Date:** 2026-12-17

## Decision
Java 25 (the current LTS) is the minimum. Framework code uses final language and library features
only: virtual threads, scoped values, records, sealed types, pattern matching, compact source
files and instance `main`, module imports, flexible constructor bodies, stream gatherers, FFM.
Structured concurrency stays behind an internal API until it's final.

## Why
A library compiled with preview features forces every user to run with `--enable-preview` and
breaks whenever the preview changes.
