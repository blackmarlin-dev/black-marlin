# 0076. Trace context across every hop

**Status:** Proposed, after launch · **Date:** 2026-12-27 · **Builds on:** [0011](0011-operations-basics.md), [0029](0029-metrics-ops-view-and-profiling.md), [0036](0036-kafka-events-and-outbox.md), [0037](0037-grpc-services-from-proto-files.md)

## Context
Every request has an id today:
- `DefaultContext.requestId()` reuses a valid incoming `X-Request-Id`, or makes eight hex
  characters;
- it goes on the response and on every log line, and marlin-client forwards it.

It stops there. A Kafka event, a gRPC call or a queue job starts a new story, so following one
user action through three services means matching timestamps. ADR 0036 left a `traceparent`
header for "when the framework has tracing", and marlin-ops sends metrics over OTLP but no spans.

W3C Trace Context (`traceparent`, `tracestate`) is the standard every tracing system reads:
OpenTelemetry, Jaeger, Zipkin, Tempo, Datadog, Honeycomb and the cloud load balancers. NestJS
leaves it to the OpenTelemetry SDK's auto-instrumentation, which patches libraries at runtime.
Marlin can't do that (no proxies, no agents in wiring), but it owns every hop, so it can carry
the context itself.

## Decision

### Phase 1: carry the context, on by default
- **In.** A valid incoming `traceparent` is continued: same trace id, a new span id for this
  hop. Without one, Marlin starts a trace. An invalid header is ignored and a new trace started,
  never an error. `tracestate` is passed through unchanged.
- **Out.** The context goes out on every hop Marlin makes:
  - marlin-client HTTP calls (`traceparent`, `tracestate`, and `X-Request-Id` as today);
  - Kafka events, in headers, and through the outbox, which stores the headers with the row;
  - gRPC calls, in metadata;
  - queue jobs, stored with the job so the worker continues the trace even hours later;
  - webhooks sent by marlin-webhooks;
  - WebSockets when ADR 0069 lands.

  Consumers, workers and gRPC services continue it, as an HTTP route does.
- **Seen.** `ctx.traceId()` and `ctx.spanId()` on `Context`. The trace id joins the request id
  on log lines (`trace=` on the console, `trace_id` and `span_id` in JSON logs, the names
  OpenTelemetry's log model uses), on audit events and on problem+json bodies as `traceId`, so a
  user's error report leads straight to the logs. The response carries `traceresponse`
  (W3C Trace Context Level 2) only when `marlin.tracing.response-header: true`.
- **Request id stays.** `X-Request-Id` keeps its meaning and format; apps and proxies that use
  it don't change.
- **Cost.** Parsing one header and generating 16 random bytes per request. No numbers are
  claimed until `benchmarks/jmh` measures the request path with it, and the phase lands only if
  the hot-path benchmark shows no regression beyond noise.
- `marlin.tracing.enabled: false` turns phase 1 off for an app that must not forward the header
  (some apps sit behind gateways that strip it anyway).

### Phase 2: spans, opt in
- `marlin.tracing.export: otlp` sends spans to the same OTLP endpoint marlin-ops already uses
  for metrics, on marlin-ops' own small exporter rather than the OpenTelemetry SDK.
- Spans Marlin makes itself, without reflection: the HTTP route (named by the route template,
  not the raw path), each marlin-client call, SQL statements through `Db` (statement text with
  values masked), Kafka publish and consume, queue enqueue and run, gRPC calls, cache hits and
  misses.
- `@Traced` on a provider method adds a span through the same generated-subclass mechanism as
  `@Transactional` (ADR 0009), and `Tracing.span("name", () -> ...)` covers any block.
- Sampling: parent-based with a ratio (`marlin.tracing.sample: 0.1`), errors always kept.
  Spans go out in batches from a bounded buffer; a full buffer drops spans and counts them in
  metrics, never slowing the request.
- The Dev UI shows the recent traces of the running app as a waterfall, from memory, with no
  collector needed in dev.

## Not doing
- Bytecode agents or runtime instrumentation.
- B3 or vendor headers in phase 1; an adapter can map them later if users ask.
- Baggage propagation (W3C Baggage) until there's a use for it.

## Consequences
- Logs from every service and every hop of one action share a trace id from phase 1, with no
  tracing backend.
- The outbox and queue tables gain a headers or trace column, with migrations written by
  `marlin add` and an upgrade note.
- Phase 2 makes Marlin apps show up in any OTLP backend without the OpenTelemetry agent.
