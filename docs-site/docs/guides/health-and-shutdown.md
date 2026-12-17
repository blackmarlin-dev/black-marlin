---
title: Health and graceful shutdown
---

# Health and graceful shutdown

## Health endpoints

Every app serves three endpoints. Each has a different purpose:

| Path | Answers 200 when | Use it for |
| --- | --- | --- |
| `/health/live` | the process can answer | Kubernetes `livenessProbe`: restart a stuck process |
| `/health/ready` | the app has started, isn't shutting down, and every health check is up | `readinessProbe` and load balancers: send traffic only here |
| `/health` | the same as `/health/ready` | tools that expect a single endpoint |

Otherwise they answer 503. `/health/live` runs no checks, so a slow database makes the app
unready rather than getting it restarted.

```json
{"status":"DOWN","checks":{"db":{"status":"DOWN","durationMs":2003,"reason":"the database didn't answer within 2 s"}}}
```

Health routes ignore the global prefix and skip global interceptors. The request logger writes
them at DEBUG, so probes don't fill the log.

### Health checks

Implement `HealthCheck` on any provider. Black Marlin finds every provider that implements it:

```java
@Injectable
public class BrokerHealth implements HealthCheck {

    private final Broker broker;

    public BrokerHealth(Broker broker) {
        this.broker = broker;
    }

    @Override
    public Health check() {
        return broker.ping() ? Health.up().with("queued", broker.queued()) : Health.down("broker unreachable");
    }
}
```

The check is named `broker`: the class name without `Health` or `HealthCheck`. Override `name()` to
change it. `Db` is a check named `db`: it borrows a connection and asks the driver whether it's
valid.

Checks run in parallel. One that throws is down, and so is one that takes longer than
`marlin.health.timeout`. A check that is still running from an earlier probe isn't started again:
it's reported down until it finishes, so a hung dependency can't pile up threads or pooled
connections. Keep checks cheap, since probes call them every few seconds.

Details (`durationMs`, `reason` and anything added with `with(...)`) are shown in the `dev` and
`test` profiles. Elsewhere responses show only each check's status, because reasons can reveal
hosts and internals. Set `marlin.health.details: true` to show them anyway.

## Graceful shutdown

On Ctrl+C, `SIGTERM` (`docker stop`, a Kubernetes pod deletion) or `RunningApp.stop()`:

1. `/health/ready` starts answering 503, with `"reason":"shutting down"`.
2. After `marlin.server.drain-delay` (default 0), the server stops accepting connections. In
   Kubernetes, set a few seconds so load balancers notice the 503 before connections are refused.
3. Requests in progress get up to `marlin.server.shutdown-grace` to finish. Any still running
   after that are cut off, with a warning.
4. Providers' `Lifecycle.onStop()` run in reverse order: pools close after the requests that used
   them.

```text
11:20:41.002  INFO    marlin                    Shutting down: finishing 2 requests (up to 10 s)
11:20:41.310  INFO    marlin                    Stopped in 308 ms
```

`marlin dev` restarts your app the same way, so a restart doesn't cut a request off midway.

## Settings

```yaml
marlin:
  health:
    timeout: 5s           # per check
    details: false        # default true in dev and test
  server:
    shutdown-grace: 10s   # time for requests in progress
    drain-delay: 0s       # time between readiness going down and the server stopping
```

Durations are written as `500ms`, `10s`, `2m`, `1h`, or in ISO-8601 (`PT10S`).

A Kubernetes setup:

```yaml
livenessProbe:
  httpGet: { path: /health/live, port: 8080 }
readinessProbe:
  httpGet: { path: /health/ready, port: 8080 }
  periodSeconds: 5
terminationGracePeriodSeconds: 30   # more than drain-delay plus shutdown-grace
```
