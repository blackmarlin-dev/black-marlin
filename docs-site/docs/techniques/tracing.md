---
title: "Distributed tracing: W3C trace context"
---

# Distributed tracing: W3C trace context

One user action often crosses several services. Black Marlin gives every request a W3C trace
id and sends it on with each call the app makes, so the log lines of every service involved share
it. You can then search your logs for one id instead of matching timestamps.

- A request with a valid `traceparent` header continues that trace, with a new span for this
  hop. A request without one starts a trace.
- Every hop the app makes carries `traceparent` and `tracestate`, and the other side continues
  the trace: HTTP calls, Kafka events, gRPC calls, queue jobs and webhooks.
- JSON log lines carry `trace_id` and `span_id`, and error responses carry `traceId`.

It is on by default and needs no tracing backend. Every system that reads W3C Trace Context reads
these headers: OpenTelemetry, Jaeger, Zipkin, Tempo, Datadog, Honeycomb, and the cloud load
balancers.

## Quick start

Nothing to set up. Call another service with a declared client (`marlin g client payments`):

```java
package com.example.shop.payments.client;

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.client.HttpClient;

@HttpClient("payments")
public interface PaymentsClient {

    record Charge(String order, long amount) {
    }

    @Post("/payments")
    void charge(@Body Charge charge);
}
```

```java
package com.example.shop.orders.service;

import com.example.shop.payments.client.PaymentsClient;
import dev.blackmarlin.annotations.Injectable;

@Injectable
public final class OrdersService {

    private final PaymentsClient payments;

    public OrdersService(PaymentsClient payments) {
        this.payments = payments;
    }

    public void pay(String orderId, long amount) {
        payments.charge(new PaymentsClient.Charge(orderId, amount));
    }
}
```

The call to payments carries `traceparent`, with the trace id of the request that called `pay`.
Payments' own log lines then show the same `trace_id`.

## Every hop

| Hop | How the trace goes | Who continues it |
| --- | --- | --- |
| marlin-client calls | `traceparent` and `tracestate` headers | the service called |
| [API gateway](../microservices/gateway.md) | the same, with the gateway as a span | the service behind it |
| [Kafka events](../microservices/kafka.md) | record headers, kept by the outbox | each `@Consumer` |
| [gRPC calls](../microservices/grpc.md) | call metadata | the gRPC service |
| [Queue jobs](queues.md) | stored with the job | its `@Worker`, even hours later |
| [Webhooks](webhooks.md) | `traceparent` on each delivery | a subscriber that reads it |

A consumer or worker runs as a new span under the hop that sent it, so its log lines carry the
same `trace_id`. A job or event sent outside any trace starts one when it runs.

## Where to see it

| Where | What |
| --- | --- |
| `ctx.traceId()`, `ctx.spanId()` | The request's trace id (32 hex characters) and this hop's span id (16) |
| `TraceContext.current()` | The same outside a route's parameters, such as in a service |
| JSON log lines | `trace_id` and `span_id`, as OpenTelemetry's log model names them |
| Text log lines | `trace=<id>` on warnings, errors and the request line of a 5xx |
| problem+json bodies | `traceId`, so a user's error report leads straight to the logs |
| Audit events | `AuditEvent.traceId()`, for an `AuditSink` |

An error response looks like this:

```json
{"type": "about:blank", "title": "Not Found", "status": 404,
 "detail": "Order 7 not found", "traceId": "4bf92f3577b34da6a3ce929d0e0e4736"}
```

`X-Request-Id` is unchanged: it keeps its format and meaning for apps and proxies that use it.

## Settings

```yaml
marlin:
  tracing:
    enabled: true            # false: no trace context, read or sent
    response-header: false   # true: responses carry traceresponse (Trace Context Level 2)
```

Turn `enabled` off for an app that must not pass the header on. With it off, `ctx.traceId()` is
`null` and nothing is added to logs, errors or calls.

An invalid `traceparent` is ignored, and the request starts a trace of its own: it is never an
error. A `tracestate` is passed on unchanged, unless it is over 512 characters.

## What it costs

A request builds its trace context the first time something reads it: a log line, an error
response or an outgoing call. That means parsing one header, or making 24 random bytes. A
request that reads none of them, such as a plain-text route without request logging, does
neither.

## Testing

Send a `traceparent` and check what comes back or goes on:

```java
TestResponse missing = app.client()
    .withHeader("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
    .get("/orders/7");
assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", missing.json(Map.class).get("traceId"));
```

With a `StubServer` standing in for the service called, `stub.lastRequest().header("traceparent")`
shows what was sent. With `TestEvents`, a delivered event runs in the trace it was published in.
Outside a request, `TraceContext.runIn` runs code in a trace of your choosing:

```java
TraceContext trace = TraceContext.start();
TraceContext.runIn(trace, () -> emails.add(new Email("ada@example.com")));
```

## Coming from Spring Boot or NestJS

| Spring Boot or NestJS | Black Marlin |
| --- | --- |
| Micrometer Tracing with a bridge, or the OpenTelemetry Java agent | Built in, no agent |
| `traceId` and `spanId` in the MDC | `trace_id` and `span_id` on JSON lines |
| NestJS: `@opentelemetry/auto-instrumentations-node`, patching libraries at runtime | Each hop Marlin makes carries the context itself |

Spans sent to a collector over OTLP come in a later phase (ADR 0076). Until then, log
collectors join the lines by `trace_id`.

## When it fails

Tracing doesn't fail a request. When a downstream service shows a different trace id, check
that the call went through marlin-client, and that `marlin.tracing.enabled` isn't `false` in
either app. A proxy between them may also be dropping `traceparent`.

When queue workers start a new trace for each job, the `marlin_queue_jobs` table predates the
trace column, and a warning in the log says so. Run `marlin add queue` again to write the
migration that adds it (see [queues](queues.md#when-it-fails)).

## Related pages

- [Logging](logging.md): the JSON fields and request ids.
- [HTTP client](http-client.md): calls that carry the trace.
- [API gateway](../microservices/gateway.md): the gateway as a hop of the trace.
- [Audit events](../security/audit-events.md): events with their trace id.
- [Kafka](../microservices/kafka.md), [gRPC](../microservices/grpc.md),
  [queues](queues.md) and [webhooks](webhooks.md): the other hops.
