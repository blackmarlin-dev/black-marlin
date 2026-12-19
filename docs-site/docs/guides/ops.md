---
title: Metrics and operations
---

# Metrics and operations

Every app records metrics about its requests, the JVM and what it waits on, such as the database
pool, queues, caches and other services. marlin-ops serves them in Prometheus format, behind a
token or a permission.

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

## Prometheus

Add marlin-ops and turn it on:

```kotlin
implementation("dev.blackmarlin:marlin-ops")
```

```yaml
marlin:
  ops:
    enabled: true
    token: ${MARLIN_OPS_TOKEN}
```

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
      - targets: ["shop:8080"]
```

## Who can reach the ops routes

marlin-ops is off until `marlin.ops.enabled: true`. Then each route needs one of:

- **The token:** `Authorization: Bearer <marlin.ops.token>`, for Prometheus and scripts. It must
  be at least 24 characters. Keep it in a [secret store](configuration.md#secrets), for example
  with `marlin secrets set marlin.ops.token --generate`. A config reload rotates it.
- **A signed-in user with the `ops:view` permission**, through the app's own sign-in and
  [access rules](security.md).

If ops is on and the app has neither a token nor an authenticator, it doesn't start, and says
which to add. Responses are sent with `Cache-Control: no-store`. They contain route templates,
counts and timings only: no request bodies, parameters, SQL values or user ids.

## Settings

| Key | Default | |
| --- | --- | --- |
| `marlin.metrics.max-series` | `1000` | Series per metric before new tag values count as `other` |
| `marlin.ops.enabled` | `false` | Serves the ops routes |
| `marlin.ops.token` | | The bearer token for Prometheus and scripts |
