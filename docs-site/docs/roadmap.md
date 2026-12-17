---
title: Roadmap
---

# Roadmap

Phases open when the previous gate is met, not on dates.

```mermaid
flowchart TD
  P0["Phase 0 · Spike"] -->|"engine chosen; generated wiring compiles and debugs cleanly"| P1
  P1["Phase 1 · Core: NestJS-style modules, DI, config, routing, build-time checks"] -->|"example app runs end to end"| P2
  P2["Phase 2 · Developer experience: Express style, CLI v1, JDBC, JWT, tests, OpenAPI, agents, native"] -->|"new developer reaches a CRUD endpoint in 10 minutes"| P3
  P3["Phase 3 · Public beta"] -->|"3 outside teams in production; 2 maintainers"| P4
  P4["Phase 4 · 1.0"]
```

## Not planned

A reactive API in the core, a runtime ORM with sessions, proxies and lazy loading, a home-grown HTTP parser or crypto, Rust inside the runtime before
1.0, industry blueprints, and performance claims that aren't backed by published benchmarks.

The full vision is in `docs/01-vision.md` in the repository.
