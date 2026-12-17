# 0001. NestJS-style modules first

**Status:** accepted · **Date:** 2026-12-06

## Context
Black Marlin offers more than one programming style over one core. Building several styles at
once would spread the core's design across untested needs.

## Decision
Build the NestJS style (`marlin-style-modules`: `@Module`, controllers, providers, guards) first.
The Express style (`marlin-style-express`) follows. Every style, the official ones included, is a
separate module on the `Style` SPI, which stays internal until 1.0.

## Consequences
- The core API is shaped by one complete style before a second one tests it.
- `Marlin.app()` (Express style) isn't available in 0.1; the placeholder module documents it.
- Opening the SPI after 1.0 avoids a public compatibility promise made too early.
