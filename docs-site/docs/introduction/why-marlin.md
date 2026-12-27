---
sidebar_position: 1
slug: /
title: Introduction
sidebar_label: What is Black Marlin
---

# Introduction

**Black Marlin** (Marlin for short) is a Java 25 backend framework for building efficient, reliable, and scalable REST services and AI-agentic backends.

**Express-simple to start, structured when you grow. Wiring you can read. A CLI that knows your app.**

## Philosophy

Java teams traditionally have to trade simplicity against structure, and structure against transparency:

- Heavyweight DI frameworks rely on runtime reflection, classpath scanning, and dynamic proxies that make startup slower and stack traces harder to follow.
- Minimalist micro-frameworks start fast, but leave teams to invent their own module boundaries, validation conventions, and CLI tooling.
- Node/TypeScript teams moving to the JVM miss the modular architecture and generator-driven workflow of NestJS.

Black Marlin bridges that gap:

- **NestJS-style architecture**: Applications are organized into cohesive **modules**, **controllers**, **providers**, **guards**, and **interceptors**. Module boundaries are enforced by the compiler.
- **Wiring you can read**: At compile time, `marlin-processor` writes each module's wiring, repositories, and validators as **plain Java source** under `build/generated`. Open it, set a breakpoint, and step through it. There are no runtime proxies, no classpath scanning, and no reflection in the framework's wiring.
- **Fail the build, not production**: Missing providers, dependency cycles, module import cycles, unknown config keys, invalid route parameters, and unprotected routes fail compilation—and every error message names the exact fix.
- **Plain blocking code on virtual threads**: Built on Java 25 virtual threads (final language features only, no `--enable-preview`), so straightforward blocking JDBC and HTTP code scales without reactive complexity.
- **A CLI that knows your app**: The `marlin` CLI (written in Rust) scaffolds projects, generates resources into the right packages, and inspects routes, module graphs, and config from `marlin-metadata.json`.
- **First-class AI & MCP**: Build tool-using AI agents inside your app (`marlin-ai`), expose tools over HTTP via `McpServer`, and let coding agents drive the CLI via `marlin mcp`.

:::info Current status (0.1)
The NestJS module style, core runtime, annotation processor, Helidon & JDK HTTP engines, typed config, OpenAPI (`/docs`), Dev UI (`/_marlin`), `marlin-data` (Postgres), JWT/OAuth2/MFA security, `marlin-grpc`, `marlin-kafka`, `marlin-ai`, and the `marlin` CLI are working today. Native images build with `marlin add native`. The Express style and in-JVM hot reload are on the [roadmap](../project/roadmap.md).
:::

## Architecture overview

```mermaid
flowchart TD
  N["NestJS-style modules<br/>@Module, @Controller, @Injectable"] --> P["marlin-processor<br/>(compile-time checks)"]
  P --> G["Generated plain Java<br/>_Wiring, _Repository, _Validator + marlin-metadata.json"]
  G --> CLI["marlin CLI<br/>routes, graph, explain, doctor"]
  G --> C["Shared Core Runtime<br/>Router · HttpPipeline · Container · Config · Lifecycle"]
  E["Express style (planned)<br/>Marlin.app()"] --> C
  C --> H["HTTP Engine on Virtual Threads<br/>Helidon 4 / JDK Server"]
```

## Coming from NestJS?

If you have used NestJS, Black Marlin's building blocks map directly:

| NestJS | Black Marlin | Documentation |
| --- | --- | --- |
| `@Module()` | `@Module` | [Modules](../overview/modules.md) |
| `@Controller()` | `@Controller` | [Controllers](../overview/controllers.md) |
| `@Injectable()` / Factory provider | `@Injectable` / `@Provides` | [Providers](../overview/providers.md) |
| Middleware | `Middleware` + `app.use(...)` | [Middleware](../overview/middleware.md) |
| Error handling | `HttpStatusException` / `ErrorHandler` | [Error handling](../overview/errors.md) |
| Validation & binding | `@Param`, `@Query`, `@Body`, `dev.blackmarlin.validation.*`, `@ParamSource` | [Validation & parameter binding](../overview/validation-and-binding.md) |
| Guards (`CanActivate`) | `Guard` + `@UseGuards`, `@Authenticated`, `@Roles`, `@Permission` | [Guards](../overview/guards.md) |
| Interceptors (`NestInterceptor`) | `Interceptor` + `@UseInterceptors`, `@Idempotent`, `@RateLimit` | [Interceptors](../overview/interceptors.md) |
| `NestFactory.create(AppModule)` | `Marlin.create(AppModule.class, args)` | [Getting started](getting-started.md) |

## Next steps

Ready to build your first service? Head over to [Getting started](getting-started.md) to install the CLI and run a project in under a minute.
