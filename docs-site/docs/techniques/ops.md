---
title: Metrics and operations
---

# Metrics and operations

Every app records metrics about its requests, the JVM and what it waits on, such as the database
pool, queues, caches and other services. marlin-ops shows them on a page for one running
instance, serves them in Prometheus format behind a token or a permission, and can push them
to OpenTelemetry.

```bash
marlin add ops
```

## What's recorded

Nothing to set up: these are recorded from startup.

| Metric | Type | Tags |
| --- | --- | --- |
| `http.server.requests` | timer | `method`, `route` (the template, such as `/orders/{id}`, or `unmatched`), `status` (`2xx`, `4xx`...) |
| `http.server.active_requests` | gauge | |
| `http.client.requests` | timer | `client` (its name, or the host), `status` (`2xx`... or `error` when there was no answer) |
| `db.pool.size`, `active`, `idle`, `pending` | gauges | `pool` (the database name) |
| `db.pool.wait` | timer | `pool` |
| `db.query.budget.exceeded` | counter | `route` |
| `queue.jobs` | gauge | `queue`, `state` (`waiting`, `delayed`, `active`, `completed`, `failed`) |
| `queue.job.runs` | timer | `queue`, `outcome` (`completed`, `retried`, `failed`) |
| `scheduler.runs`, `failures`, `skipped`, `elsewhere` | counters | `job` |
| `cache.gets` | counter | `cache`, `result` (`hit`, `miss`, `bypass`) |
| `cache.evictions` | counter | `cache` |
| `mail.sends` | counter | `result` (`sent`, `failed`) |
| `jvm.memory.used`, `committed`, `max`, `used_after_gc` | gauges, bytes | `area` (`heap`, `nonheap`) |
| `jvm.gc.collections`, `jvm.gc.time` | counter, gauge | `collector` |
| `jvm.threads.live`, `daemon`, `peak`, `jvm.classes.loaded` | gauges | |
| `jvm.threads.virtual.pinned` (marlin-ops) | counter | |
| `process.cpu.usage`, `system.cpu.usage`, `process.cpu.time`, `process.uptime` | gauges | |
| `process.files.open`, `process.files.max` | gauges | |

Each module records its metrics only when the app uses it. Requests to `/health`, the Dev UI and
the ops routes aren't counted in `http.server.requests`.

Timers count events into fixed buckets from 1 ms to 60 s; percentiles are estimated from them.

## Your own metrics

Inject `Metrics`:

```java
public class Checkout {

    private final Metrics metrics;

    public Checkout(Metrics metrics) {
        this.metrics = metrics;
    }

    public Receipt pay(Cart cart) {
        long started = System.nanoTime();
        Receipt receipt = charge(cart);
        metrics.timer("shop.checkout", "Checkouts, by payment method", "method", cart.paymentMethod().name())
            .recordNanos(System.nanoTime() - started);
        metrics.counter("shop.revenue_cents", "Revenue taken").add(receipt.totalCents());
        return receipt;
    }
}
```

- Names are dotted lower-case words. Tags come in name and value pairs, with the same names each
  time.
- **Keep tag values to a small, known set:** a status, a plan, a route template. Never an id, an
  email or a raw path. Past `marlin.metrics.max-series` (1,000) series per metric, new values are
  counted under `other`, and a warning names the metric.
- For a value something else already keeps, register a gauge once:
  `metrics.gauge("shop.carts.open", "Carts not checked out", "", carts::openCount)`.
- A provider that implements `MetricsSource` registers its metrics when the app starts.

## The ops view

With marlin-ops on (see [below](#prometheus)), `/_marlin/ops` shows what one instance is doing:

- **Now:** requests per second, the share that failed with a 5xx, p95 latency, heap in use after
  the last garbage collection, CPU, and database connections in use.
- **The last 15 minutes:** latency (p50, p95, p99), requests per second, heap and CPU, one point
  every 5 seconds. The instance keeps these in memory, so the page opens with them.
- **Routes:** each route template's rate, 5xx count, percentiles and share of the time spent,
  over the last 5 minutes. Sort by any column.
- **What it waits on:** database pools, calls to other services, queues, caches and
  [pinned virtual threads](#pinned-virtual-threads).
- **Health** as `/health/ready` reports it, and scheduled jobs' runs.
- **Diagnose:** [profiles and thread dumps](#profiles-and-thread-dumps).

It updates every 5 seconds; Pause stops that while you read. If the app can't be reached, the
page keeps the last numbers and says how old they are.

In a browser, sign in to the app as a user with `ops:view`, or paste the ops token: the page keeps
it in that tab only and sends it only to the app. The page loads nothing from other sites.

Each instance shows its own numbers. To see every instance together, or keep history longer than
15 minutes, scrape the metrics with Prometheus.

## Profiles and thread dumps

Both use what ships with the JDK, and both need the ops token or the `ops:act` permission
(`ops:view` only reads).

**A profile** records the instance with JDK Flight Recorder for 10 seconds to 2 minutes, using
JFR's `profile` settings. When it ends, the view shows the hottest methods (CPU samples in the
method itself, and with what it calls) and where memory was allocated, with the first frame in
your code or a library rather than the JDK. **Download .jfr** gives you the recording for JDK
Mission Control. One profile runs at a time on an instance. The last 3 are kept in a temporary
folder and deleted when the app stops.

The recording leaves out JFR's events that can hold secrets: environment variables, system
properties (including `-D` values), the JVM's command line and other processes.

**A thread dump** lists every thread, virtual threads included, grouped by state and stack, most
common first, with **Download JSON** for the JDK's full dump.

Scripts can call the same routes with the token:

```bash
curl -X POST -H "Authorization: Bearer $MARLIN_OPS_TOKEN" "https://shop.example.com/_marlin/ops/api/profile?seconds=30"
curl -H "Authorization: Bearer $MARLIN_OPS_TOKEN" https://shop.example.com/_marlin/ops/api/profiles
curl -H "Authorization: Bearer $MARLIN_OPS_TOKEN" -o profile.jfr "https://shop.example.com/_marlin/ops/api/profile/file?id=1"
curl -X POST -H "Authorization: Bearer $MARLIN_OPS_TOKEN" https://shop.example.com/_marlin/ops/api/thread-dump
```

Each profile and thread dump is an [audit event](../security/overview.md), `ops.profile` or
`ops.thread-dump`. In the browser, the view's buttons send the token you pasted, or your sign-in.
If you signed in with a session cookie, the app's CSRF check applies to these actions. The page
doesn't hold the CSRF token, so use the ops token or a bearer sign-in there.

### From the terminal

```bash
marlin ops profile --url https://shop.example.com --seconds 30
```

It starts a profile, waits for it, saves the `.jfr` file (`--out` to choose where) and prints the
hottest methods. The token comes from `MARLIN_OPS_TOKEN`, then the project's `.env`, then
`marlin.ops.token` in `secrets-<profile>.yml` (`--profile`, `dev` by default) with this machine's
key. The requests go through `curl`, with the token on its standard input, never its command line.

### Pinned virtual threads

A virtual thread that blocks while pinned holds its carrier thread, and too many of those leave
other virtual threads waiting. Since JDK 24 `synchronized` no longer pins; native code and
blocking inside a class initializer still do. While ops is on, a JFR stream counts each time a
virtual thread stays pinned for over 20 ms. The view lists the stacks it happened in, and the
count is the metric `jvm.threads.virtual.pinned`. Turn it off with
`marlin.ops.jfr.pinned: false`.

A runtime without the `jdk.jfr` module (a jlink image that leaves it out), or a native image built
without `--enable-monitoring=jfr`, can't profile or watch pinning. The view says so; the rest
works.

## Prometheus

`marlin add ops` adds marlin-ops and turns it on:

```kotlin
implementation("dev.blackmarlin:marlin-ops")
```

```yaml
marlin:
  ops:
    enabled: true
    token: ${MARLIN_OPS_TOKEN:}
```

It also puts `MARLIN_OPS_TOKEN` in `.env.example` and a test token in `application-test.yml`.
When the dev profile has [encrypted secrets](../overview/configuration.md#secrets), it generates a dev token
into `secrets-dev.yml`; otherwise it says how to add one.

The metrics are at `/_marlin/ops/metrics`, in Prometheus text format. Names follow Prometheus
conventions: `http.server.requests` becomes the histogram `http_server_requests_seconds`, and
counters end in `_total`.

```yaml
# prometheus.yml
scrape_configs:
  - job_name: shop
    metrics_path: /_marlin/ops/metrics
    authorization:
      credentials_file: /etc/prometheus/shop-ops-token
    static_configs:
      - targets: ["shop:6275"]
```

On Kubernetes, `marlin add kubernetes` gives the pods of an app with marlin-ops the usual scrape
annotations (`prometheus.io/scrape`, `prometheus.io/path: /_marlin/ops/metrics`,
`prometheus.io/port`). A scrape job that discovers pods by them must still send the token, with
`authorization` as above.

## OpenTelemetry

Set an OTLP/HTTP endpoint and the app pushes its metrics there every minute, and once more when
it stops:

```yaml
marlin:
  ops:
    otlp:
      endpoint: ${OTLP_ENDPOINT:}        # such as http://otel-collector:4318
      headers:
        x-api-key: ${OTLP_API_KEY:}      # for a hosted backend; never logged, masked in config output
```

That works with the OpenTelemetry Collector and with hosted backends that accept OTLP over HTTP
(not gRPC, port 4317). `/v1/metrics` is added to the endpoint unless it's there already. Counters
go as cumulative sums, gauges as gauges and timers as histograms with the same buckets as
Prometheus. Names keep their dots (`http.server.requests`), with units `s` and `By`. The
resource says which app and instance sent them: `service.name` (`app.name`), `service.version`
(`app.version`), `service.instance.id`, `host.name` and `deployment.environment.name` (the
profiles).

The push works whether or not `marlin.ops.enabled` is on. If the endpoint can't be reached, the
app logs one warning, keeps running and tries again at the next interval.

## Who can reach the ops routes

marlin-ops is off until `marlin.ops.enabled: true`. Then the view's data and the metrics need
one of these (the page itself holds no data):

- **The token:** `Authorization: Bearer <marlin.ops.token>`, for Prometheus and scripts. It must
  be at least 24 characters. Keep it in a [secret store](../overview/configuration.md#secrets), for example
  with `marlin secrets set marlin.ops.token --generate`. A config reload rotates it.
- **A signed-in user with the `ops:view` permission**, through the app's own sign-in and
  [access rules](../security/overview.md). Profiles and thread dumps need `ops:act`.

If ops is on and the app has neither a token nor an authenticator, it doesn't start, and says
which to add. Responses are sent with `Cache-Control: no-store`. They contain route templates,
counts and timings only: no request bodies, parameters, SQL values or user ids.

## Settings

| Key | Default | |
| --- | --- | --- |
| `marlin.metrics.max-series` | `1000` | Series per metric before new tag values count as `other` |
| `marlin.ops.enabled` | `false` | Serves the ops view, its data and the metrics |
| `marlin.ops.token` | | The bearer token for Prometheus and scripts |
| `marlin.ops.jfr.pinned` | `true` | Watches for pinned virtual threads with a JFR stream |
| `marlin.ops.otlp.endpoint` | | An OTLP/HTTP endpoint to push metrics to; empty pushes nothing |
| `marlin.ops.otlp.interval` | `PT60S` | How often metrics are pushed |
| `marlin.ops.otlp.headers.<name>` | | Headers sent with each push, such as a backend's API key; masked |
