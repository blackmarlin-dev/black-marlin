---
title: Metrics and operations (Prometheus, OpenTelemetry)
---

# Metrics and operations

Every app records metrics about its requests, the JVM and what it waits on: the database pool,
queues, caches and other services. marlin-ops is the Black Marlin counterpart of Spring Boot
Actuator's metrics endpoints. It shows the metrics on a page for one running instance, serves
them in Prometheus format behind a token or a permission, pushes them to OpenTelemetry, and
records profiles and thread dumps.

## Quick start

```bash
marlin add ops
```

```text
Updated build.gradle.kts
Updated src/main/resources/application.yml
Updated src/main/resources/application-test.yml
Updated .env.example
```

It adds marlin-ops and turns it on:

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
When the dev profile has [encrypted secrets](../overview/configuration.md#secrets), it generates
a dev token into `secrets-dev.yml`; otherwise it says how to add one.

Start the app with a token of at least 24 characters, and read the metrics:

```bash
curl -H "Authorization: Bearer $MARLIN_OPS_TOKEN" \
  http://localhost:6275/_marlin/ops/metrics
```

```text
# HELP http_server_requests_seconds Requests handled, by route and status class
# TYPE http_server_requests_seconds histogram
...
http_server_requests_seconds_count{method="GET",route="/hello/{name}",status="2xx"} 1
...
# HELP mail_sends_total Emails handed to the mail server, by result
# TYPE mail_sends_total counter
mail_sends_total{result="failed"} 0
mail_sends_total{result="sent"} 1
```

Without the token the route answers 401. The page for people is `/_marlin/ops`; see
[the ops view](#the-ops-view).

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

Inject `Metrics` and create a counter, a timer or a gauge. In the shelf app from
[First steps](../introduction/first-steps/index.md), `BookmarkSharing` counts the bookmarks
people share by email:

```java
package com.example.shelf.bookmarks.service;

import com.example.shelf.bookmarks.entity.Bookmark;
import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.core.metrics.Counter;
import dev.blackmarlin.core.metrics.Metrics;
import dev.blackmarlin.mail.Email;
import dev.blackmarlin.mail.Mailer;
import java.util.Map;
import java.util.UUID;

@Injectable
public class BookmarkSharing {

    private final Mailer mailer;
    private final BookmarksService bookmarks;
    private final Counter shared;

    public BookmarkSharing(Mailer mailer, BookmarksService bookmarks, Metrics metrics) {
        this.mailer = mailer;
        this.bookmarks = bookmarks;
        this.shared =
            metrics.counter("shelf.bookmarks.shared", "Bookmarks shared by email");
    }

    /** Queues the email: it's sent after the transaction commits, with retries. */
    public void share(String ownerId, UUID id, String to) {
        Bookmark bookmark = bookmarks.findById(ownerId, id);   // 404 when it isn't theirs
        mailer.queue(Email.to(to)
            .subject("A bookmark for you: " + bookmark.title())
            .template("emails/shared",
                Map.of("title", bookmark.title(), "url", bookmark.url())));
        shared.increment();
    }
}
```

The counter is created once, in the constructor, and the same object is returned for the same
name and tags. Prometheus sees it as `shelf_bookmarks_shared_total`:

```text
# HELP shelf_bookmarks_shared_total Bookmarks shared by email
# TYPE shelf_bookmarks_shared_total counter
shelf_bookmarks_shared_total 1
```

A timer records how long something took:

```java
long started = System.nanoTime();
int saved = imports.importAll(ownerId, rows);
String size = saved > 100 ? "large" : "small";
metrics.timer("shelf.imports", "Bookmark imports, by size", "size", size)
    .recordNanos(System.nanoTime() - started);
```

- Names are dotted lower-case words. Tags come in name and value pairs, with the same names each
  time.
- **Keep tag values to a small, known set:** a status, a plan, a route template. Never an id, an
  email or a raw path. Past `marlin.metrics.max-series` (1,000) series per metric, new values are
  counted under `other`, and a warning names the metric.
- For a value something else already keeps, register a gauge once:
  `metrics.gauge("shelf.imports.running", "Imports in progress", "", running::get)`.
- A provider that implements `MetricsSource` registers its metrics when the app starts. The
  database pool and the HTTP clients use it.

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
OPS=https://shelf.example.com/_marlin/ops/api
AUTH="Authorization: Bearer $MARLIN_OPS_TOKEN"
curl -X POST -H "$AUTH" "$OPS/profile?seconds=30"
curl -H "$AUTH" "$OPS/profiles"
curl -H "$AUTH" -o profile.jfr "$OPS/profile/file?id=1"
curl -X POST -H "$AUTH" "$OPS/thread-dump"
```

Each profile and thread dump is an [audit event](../security/audit-events.md), `ops.profile` or
`ops.thread-dump`. In the browser, the view's buttons send the token you pasted, or your sign-in.
If you signed in with a session cookie, the app's CSRF check applies to these actions. The page
doesn't hold the CSRF token, so use the ops token or a bearer sign-in there.

### From the terminal

```bash
marlin ops profile --url https://shelf.example.com --seconds 30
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

The metrics are at `/_marlin/ops/metrics`, in Prometheus text format. Names follow Prometheus
conventions: `http.server.requests` becomes the histogram `http_server_requests_seconds`, and
counters end in `_total`.

```yaml
# prometheus.yml
scrape_configs:
  - job_name: shelf
    metrics_path: /_marlin/ops/metrics
    authorization:
      credentials_file: /etc/prometheus/shelf-ops-token
    static_configs:
      - targets: ["shelf:6275"]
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
      endpoint: ${OTLP_ENDPOINT:}   # such as http://otel-collector:4318
      headers:
        # For a hosted backend; never logged, masked in config output.
        x-api-key: ${OTLP_API_KEY:}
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
  [access rules](../security/access-rules.md). Profiles and thread dumps need `ops:act`.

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

## Testing

Tests take `Metrics` as a parameter and read a counter back. The test token that
`marlin add ops` put in `application-test.yml` lets a test read the Prometheus text too:

```java
package com.example.shelf.bookmarks.controller;

import static com.example.shelf.bookmarks.controller.BookmarksControllerTest.signedIn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.shelf.AppModule;
import com.example.shelf.bookmarks.entity.Bookmark;
import dev.blackmarlin.core.metrics.Metrics;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class BookmarkMetricsTest {

    @Test
    void aShareIsCounted(TestClient client, Metrics metrics) {
        var hal = signedIn(client, "hal@mail.test");
        var jdk = Map.of("url", "https://openjdk.org", "title", "OpenJDK");
        Bookmark saved = hal.post("/bookmarks", jdk).json(Bookmark.class);
        long before = metrics.counter("shelf.bookmarks.shared", "").count();

        hal.post("/bookmarks/" + saved.id() + "/share", Map.of("to", "ida@example.com"));

        assertEquals(before + 1, metrics.counter("shelf.bookmarks.shared", "").count());
    }

    @Test
    void prometheusReadsTheMetricsWithTheToken(TestClient client) {
        var prometheus = client.withHeader("Authorization",
            "Bearer test-only-ops-token-0123456789abcdef");

        String text = prometheus.get("/_marlin/ops/metrics").body();

        assertTrue(text.contains("# TYPE shelf_bookmarks_shared_total counter"), text);
        assertTrue(text.contains("http_server_requests_seconds_bucket{"), text);
        assertEquals(401, client.get("/_marlin/ops/metrics").status());
    }
}
```

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| Actuator and Micrometer | `@willsoto/nestjs-prometheus` or `prom-client` | marlin-ops, `marlin add ops` |
| `MeterRegistry` | `@InjectMetric()` | `Metrics` |
| `/actuator/prometheus` | `/metrics` | `/_marlin/ops/metrics`, behind a token or `ops:view` |
| `management.endpoints.web.exposure` | Your own guard | `marlin.ops.enabled`, the token and permissions |
| Spring Boot Admin, or Grafana | Grafana | `/_marlin/ops` for one instance, Grafana for many |
| `micrometer-registry-otlp` | The OpenTelemetry SDK | `marlin.ops.otlp.endpoint` |
| `/actuator/threaddump`, JFR by hand | `--cpu-prof` | Profiles and thread dumps in the view, `marlin ops profile` |

`/health` is part of core, not marlin-ops; see [Health checks](../fundamentals/health-and-shutdown.md).

## When it fails

**A metric name that isn't dotted lower-case words** fails where the metric is created. In the
constructor above, that stops the app as it starts:

```text
IllegalArgumentException: The metric name 'shelf.bookmarksShared' isn't allowed. Use
  dotted lower-case words, such as shop.orders.placed.
```

**A tag without a value**, such as `metrics.counter("shelf.bookmarks.shared", "...", "via")`:

```text
IllegalArgumentException: Tags for metric shelf.bookmarks.shared come in name and value
  pairs, but 1 string was given: [via]. Give each tag name a value, such as "plan", "pro".
```

**One name used for two kinds of metric**, such as a timer named like the counter:

```text
IllegalArgumentException: Metric shelf.bookmarks.shared is already a counter. Give the
  timer another name.
```

**Too many tag values.** Tagging shares by the recipient's domain grows a series for every
domain. Past `marlin.metrics.max-series`, the log warns once and the rest count under `other`:

```text
WARN  marlin.metrics  Metric shelf.bookmarks.shared_to reached 1000 series, so new tag
  values are counted under 'other'. Tag it with a small set of values (a route template,
  not a path), or raise marlin.metrics.max-series.
```

**A short token** stops the app as it starts:

```text
IllegalStateException: marlin.ops.token is 9 characters; use at least 24, such as one
  from `marlin secrets set marlin.ops.token --generate`.
```

**A scrape without the token** answers 401, and the request log says what to send:

```text
GET  /_marlin/ops/metrics  401  2.4 ms  Sign in first: send an Authorization: Bearer
  <token> header, sign in for a session cookie or send an X-Api-Key header.
```

## Related pages

- [Health checks](../fundamentals/health-and-shutdown.md): `/health/live` and `/health/ready`
- [Logging](logging.md): the request log, and JSON lines for a log collector
- [Kubernetes](../deployment/kubernetes.md): the Prometheus scrape annotations on the pods
- [Access rules](../security/access-rules.md): the `ops:view` and `ops:act` permissions
