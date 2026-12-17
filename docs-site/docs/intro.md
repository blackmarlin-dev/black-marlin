---
sidebar_position: 1
slug: /
title: What is Black Marlin?
---

# What is Black Marlin?

Black Marlin (Marlin for short) is a Java 25 backend framework for REST services and AI agents.

- **NestJS-style structure.** An app is a graph of modules. Each module lists its controllers and
  providers, and shares only what it exports. The build fails when a module uses something it
  can't see.
- **Wiring you can read.** At compile time, `marlin-processor` writes each module's wiring as
  plain Java. Open it, set a breakpoint, step through it. There are no runtime proxies, no
  classpath scanning and no reflection in the wiring.
- **A CLI that knows your app.** The `marlin` CLI creates projects, generates code into the right
  package, registers it in the right module, and explains routes and modules from the metadata the
  processor writes.
- **Developer joy.** Config profiles and `.env` without extra libraries, Swagger UI at `/docs`, a Dev
  UI at `/_marlin`, restart on change.
- **First-class agentic.** Apps run AI agents with tools and expose them over MCP. Coding agents
  drive the CLI through `marlin mcp`.

:::info Status
This is the **0.1 skeleton**. The NestJS style, core runtime, processor, JDK engine, config, OpenAPI,
Dev UI, testing helpers, JDBC, JWT security, `marlin-ai` and the CLI work. The Express style, the
production HTTP engine, in-JVM reload, Dev Services and native builds are next. See the
[roadmap](roadmap.md).
:::

```mermaid
flowchart TD
  N["NestJS-style modules"] --> P["Annotation processor (compile time)"]
  P --> G["Generated wiring: plain .java + marlin-metadata.json"]
  G --> CLI["marlin CLI: routes, graph, explain"]
  G --> C["Core: router, middleware, container, config"]
  E["Express style (planned)"] --> C
  C --> H["HTTP engine on virtual threads"]
```
