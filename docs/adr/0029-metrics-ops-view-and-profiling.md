# 0029. Metrics, the ops view and profiling

**Status:** accepted · **Date:** 2026-12-19

## Context
The Dev UI (`/_marlin`, dev profile only) shows queries, routes, config, jobs, queues and mail.
In production an app shows only `/health` and its logs (ADR 0011). To find out why an instance is slow or out of
memory, teams add Micrometer or the OpenTelemetry agent, a Prometheus server, Grafana dashboards,
and JDK Mission Control for profiles. Each needs setup before the first incident, so most small
teams find out what they're missing during one.

What the app needs to answer, in order of how often it's asked:

- Is it healthy, and how busy is it: request rate, errors, latency by route.
- Is the JVM the problem: heap, GC pauses, CPU, threads.
- Is something it waits on the problem: the database pool, queues, caches, other services.
- Where does the time go: a CPU and allocation profile of the running process.
- Are virtual threads pinned to their carrier threads, which serializes work and can
  deadlock under load.

ADR 0014 left query budgets logging in production "until metrics exist". The vision lists
OpenTelemetry metrics and traces under operations.

What others do: Spring Boot Actuator exposes metrics and thread dumps as JSON endpoints through
Micrometer and leaves the UI to Spring Boot Admin or Grafana. Quarkus has a Dev UI for
development and Micrometer or OpenTelemetry extensions for production. Neither ships a production
view or on-demand profiles.

## Decision

### O1. Metrics in core
Core gains `dev.blackmarlin.core.metrics`: a `Metrics` registry the app always has, and three
instruments:

- `Counter`: a `LongAdder`.
- `Gauge`: a supplier read when metrics are collected.
- `Timer`: counts, a sum and a fixed set of buckets, from 1 ms to 60 s on a log scale.
  Percentiles are estimated from the buckets, and Prometheus gets them as a histogram.

Instruments have a name and tags. **Tags must stay bounded**: requests are tagged with the route
template (`/orders/{id}`), never the raw path, and the status class (`2xx`, `4xx`, `5xx`).
Registering a tag value past `marlin.metrics.max-series` (1,000 per name) folds it into
`other`, and a warning names the metric.

Built in, with no setup:

| Area | Metrics |
| --- | --- |
| HTTP | `http.server.requests` timer by method, route and status class; requests in flight |
| JVM | heap and non-heap used and committed, GC count and pause time, live platform threads, classes loaded, process and system CPU, uptime |
| Database | `db.pool` active, idle, waiting and size per `Db`; `db.queries` timer; query budget overruns |
| Calls out | `http.client.requests` timer by client and status class |
| Queues, jobs, caches, mail | queue depth by state, job runs and failures, cache hits, misses and evictions, mail sent and failed |

Modules register their metrics through `app.metrics()` from their `Feature`, so marlin-data,
marlin-queue and the others depend on core only. Apps add their own by injecting `Metrics`.

Why not Micrometer or the OpenTelemetry SDK: core stays small. The set of metrics is
bounded, and both export formats are short to write. A bridge to either can come later behind
the same `Metrics`.

### O2. The ops endpoints and who can reach them
A new module, **marlin-ops**, for production:

- `/_marlin/ops`: the ops view page.
- `/_marlin/ops/api/*`: the JSON the page reads.
- `/_marlin/ops/metrics`: the metrics in Prometheus text format.

marlin-ops is **off until `marlin.ops.enabled: true`**. Once on, every route needs one of:

- `Authorization: Bearer <marlin.ops.token>`. The token is a `Secret` (ADR 0024), meant for
  Prometheus and scripts, and compared in constant time.
- A signed-in user with the `ops:view` permission. Profiles and thread dumps need `ops:act`. This
  goes through the app's own authentication and deny-by-default access (ADR 0015).

Startup fails if ops is on and the app has neither a token nor an authenticator, saying to set
`marlin.ops.token`. Responses carry `Cache-Control: no-store`. Every action (profile, thread dump)
is an audit event (`ops.profile`, `ops.thread-dump`).

The page and JSON hold no request bodies, headers, parameters, SQL values or user ids: only
route templates, counts and timings.

### O3. The ops view
One page, built like the Dev UI: HTML, CSS and plain JavaScript in the module, with no build step
and no third-party scripts. It polls `/_marlin/ops/api/snapshot` every 5 seconds. marlin-ops
keeps 15 minutes of snapshots in memory (every 5 seconds), so the page opens with recent history
rather than empty charts. It shows:

- **Requests:** rate, error rate, p50, p95 and p99, and the slowest and busiest routes.
- **JVM:** heap after GC against the maximum, GC pauses, CPU, threads.
- **Waiting on:** database pools (in use, idle, waiting), queues, caches, calls to other
  services, and pinned virtual threads.
- **Health:** each check, as `/health/ready` reports it.
- **This instance:** version, profiles, uptime, the config version (ADR 0024), Java version.

The view covers one instance. Across instances, use the Prometheus endpoint or the OTLP export
(O5).

### O4. Profiles, pinned threads and thread dumps
Using JDK Flight Recorder, which ships with the JDK:

- **On-demand profile:** `POST /_marlin/ops/api/profile?seconds=30` (at most 120 seconds, one at
  a time per instance). It records with JFR's `profile` settings. When done, the page shows the
  hottest methods (self and total samples) and the top allocation sites, and offers the `.jfr`
  file for JDK Mission Control. The last three recordings are kept in a temporary directory and
  deleted at shutdown.
- **Pinned virtual threads:** a JFR stream of `jdk.VirtualThreadPinned` (over 20 ms), always on
  while ops is on. It's counted as a metric, and the view lists the most frequent stacks. On by
  default; `marlin.ops.jfr.pinned: false` turns it off.
- **Thread dump:** `HotSpotDiagnosticMXBean.dumpThreads` in JSON, which includes virtual threads,
  summarized by state and offered as a file.

In a native image JFR has fewer events. The view says which parts aren't available rather than
failing.

### O5. Export
- **Prometheus:** text format 0.0.4 at `/_marlin/ops/metrics`. `marlin add kubernetes` adds the
  scrape annotations when the app has marlin-ops.
- **OTLP:** with `marlin.ops.otlp.endpoint` set, metrics are pushed every
  `marlin.ops.otlp.interval` (60 s) as OTLP/HTTP JSON. That works with the OpenTelemetry
  Collector and with hosted backends that accept OTLP, using `marlin.ops.otlp.headers` for their
  API key (a `Secret`).

### O6. A richer Dev UI
The Dev UI gains these sections, reading the same data as the ops view (no auth in the dev
profile, as today):

- **Overview:** the ops view's request and JVM panels for this dev process.
- **Caches:** `Caches.stats()` (ADR 0028), with a Clear button per cache.
- **Health:** each check and its details.
- **Modules:** the module graph from `marlin-metadata.json`, with each module's imports,
  exports, providers and controllers.
- **Logs:** the last 500 log events, filterable by level and linked to their request by request
  id.

marlin-dev stays dev-only; `marlin build` still leaves it out. marlin-ops is the production
module, and an app can have both.

### CLI
`marlin add ops` adds marlin-ops and `marlin.ops.enabled` / `token` settings, with
`MARLIN_OPS_TOKEN` in `.env.example`, and gives a signed-in role `ops:view` when the app has
access roles. `marlin ops profile --url <app> --seconds 30` downloads a profile using the token.

### Order
1. O1 metrics in core, the Prometheus endpoint and the O2 access rules.
2. O3 the ops view and O6 the Dev UI sections.
3. O4 profiles, pinned threads and thread dumps.
4. O5 OTLP export, `marlin add ops`, `marlin ops profile` and the Kubernetes annotations.

## Not doing
- **Distributed traces.** Spans across services need context propagation through every client,
  queue and job, plus a trace store to read them. That's its own step after this one, on the
  same OTLP export. Until then, the request id (`X-Request-Id`) is passed to other services and
  is in every log line.
- **Alerts and dashboards across instances.** Prometheus, Grafana and hosted backends do this;
  the ops view is for one instance, now.
- **A separate management port.** Use the token and a network policy; a port can come later if
  apps ask.
- **Heap dumps from the view.** They contain everything in memory, including secrets and personal
  data. Use `jcmd` on the host, where access is already controlled.
- **Changing log levels from the view.** Config reload (ADR 0024) already does this for
  `marlin.log.*`.

## Consequences
- Every app records request metrics. The hot path adds a counter and a bucket increment per
  request; `benchmarks/engines` measures it before and after, and no overhead figure is claimed
  until it does.
- Core gains the `metrics` package; modules register their own metrics.
- Query budgets (ADR 0014) become a metric, `db.query.budget.exceeded`, as well as a log line.
- A production app now has a page with real data behind a token. The docs say to keep the token
  in a secret store, and to rotate it like any other `Secret`.

## As built
- **O1** is `dev.blackmarlin.core.metrics`: `Metrics` (counters, function counters, gauges and
  timers, capped at `marlin.metrics.max-series` series per metric, with `other` past it),
  `Timer` (15 fixed buckets, 1 ms to 60 s, read as a `Snapshot`), `MetricFamily` and
  `MetricsSource` for modules. `JvmMetrics` registers memory, GC, threads, CPU and classes. The
  HTTP pipeline records `http.server.requests` by route template (`unmatched` when none matched);
  marlin-data, marlin-client, marlin-queue, marlin-scheduler, marlin-cache and marlin-mail
  register their own, and `QueryBudgetInterceptor` counts `db.query.budget.exceeded`.
- **O2:** `OpsAccess` checks the bearer token in constant time or the `ops:view` / `ops:act`
  permission, re-reads the token on a config reload, and stops startup when ops is on and nobody
  could reach it. Every ops response is `Cache-Control: no-store`. `PrometheusText` writes format
  0.0.4.
- **O3:** `OpsSampler` reads the metrics every 5 s and keeps 180 points; tables cover the last
  5 minutes. `OpsPage` is one HTML page in a text block with a strict CSP, inline SVG charts and
  light and dark themes; the token is kept in `sessionStorage`.
- **O4:** `OpsProfiler` records with JFR's `profile` settings, leaving out events that can hold
  secrets (environment variables, system properties, process command lines), for up to 120 s,
  keeps the last 3 files until the app stops, and summarises CPU and allocation samples.
  `OpsPinned` streams `jdk.VirtualThreadPinned` over 20 ms and adds the counter
  `jvm.threads.virtual.pinned`. `OpsThreadDump` uses `HotSpotDiagnosticMXBean.dumpThreads` in
  JSON and groups stacks by state. Profiles and thread dumps are audited (`ops.profile`,
  `ops.thread-dump`). `Jfr` answers 501 with the fix when the JDK has no JFR.
- **O5:** `OpsOtlp` pushes OTLP/HTTP JSON to `marlin.ops.otlp.endpoint` (with `/v1/metrics`
  added), every `marlin.ops.otlp.interval` and once at stop, whether or not the view is on.
  Counters are cumulative monotonic sums, timers histograms with the timer's buckets; the
  resource carries `service.name`, `service.version`, `service.instance.id`, `host.name` and the
  profiles. `marlin.ops.otlp.headers.*` are masked through `Config.markSecret`, now public. A
  failing endpoint is logged once until a push works again. `marlin add kubernetes` adds the
  `prometheus.io/*` pod annotations when the build has marlin-ops.
- **O6:** `RecentLogs` in marlin-logging (500 events, dev only), `DevOverview` and the Dev UI
  sections Overview, Logs, Caches, Health and Modules. `CompletedRequest` gained the request id,
  so a query or log line links to its request.
- **CLI:** `marlin add ops` writes the dependency, `marlin.ops.enabled` / `token` /
  `otlp.endpoint`, a test token and `.env.example` entries. When `secrets-dev.yml` is set up, it
  generates a dev token into it; otherwise it says how to add one. `marlin ops profile` drives the
  routes through `curl` with the token on stdin, so the CLI needs no TLS library.
- **Different from the decision:**
  - The Dev UI overview shows totals since the process started, not 15-minute charts; the dev
    process restarts too often for history to help.
  - `marlin add ops` doesn't grant `ops:view` to a role. Which role should see production
    internals is the app's decision; the note says how to grant it with access rules.
  - The ops page can't send the CSRF header of cookie sessions, so profiles and thread dumps from
    the page need the token or a bearer sign-in. Viewing works with a cookie session.
  - The OTLP export wasn't tried against a running OpenTelemetry Collector here; tests check the
    JSON against the OTLP encoding with a stub server.
- **Overhead:** `benchmarks/engines/results/2026-12-19-metrics-overhead.md`. On a laptop, under
  load, recording a request takes about 1.4% (Helidon) and 0.7% (JDK) of CPU samples, after
  request timers were cached per route. Throughput runs on that laptop varied more between runs of
  one build than between builds, so they give no overhead figure.
- Tests: `MetricsTest` in core; `OpsTest`, `OpsViewTest`, `OpsActionsTest` and `OpsOtlpTest` in
  marlin-ops; `DevUiTest` in marlin-dev and `RecentLogsTest` in marlin-logging; CLI tests for
  `marlin add ops`, the Kubernetes annotations and `marlin ops`; the generated-app e2e adds ops
  and reads the metrics with the test token.
