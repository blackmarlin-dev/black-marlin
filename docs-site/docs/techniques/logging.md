---
title: Logging
---

# Logging

New projects include `marlin-logging`, which prints one line per event in aligned columns:

```text
  ◆ Black Marlin 0.1.0  ·  shop-api  ·  ready in 182 ms

    listening  http://127.0.0.1:6275
    docs       http://127.0.0.1:6275/docs
    dev ui     http://127.0.0.1:6275/_marlin
    profile    dev
    routes     9 routes · modules style · helidon engine on virtual threads

11:07:01.204  GET     /orders/42                200    3.1 ms
11:07:01.531  POST    /orders                   400    1.0 ms   2 fields are invalid: customer, email
11:07:01.877  INFO    orders.OrdersService      Placed order 43  total=1200
11:07:02.010  ERROR   marlin.http               Unhandled error on GET /payments/7  req 3f9a1c2b
              NullPointerException: Cannot invoke "Payment.amount()" because "p" is null
                at com.example.shop.payments.PaymentsService.find(PaymentsService.java:31)
                at com.example.shop.payments.PaymentsController.get(PaymentsController.java:18)
                … 23 more frames (MARLIN_LOG_FRAMES=all shows them)
11:07:02.011  GET     /payments/7               500     12 ms   req 3f9a1c2b
```

On a terminal, levels and statuses are coloured: green for success, yellow for client errors and
warnings, red for server errors. Slow requests turn yellow after 500 ms and red after 2 s.

## Text or JSON

You choose the format. Text, above, is for people reading a terminal. JSON writes one object per
line, for log collectors such as Loki, Elasticsearch, CloudWatch or Datadog:

```json
{"time":"2026-12-17T10:07:01.204Z","level":"INFO","logger":"dev.blackmarlin.requests","message":"GET /orders/42 200 3.1 ms","method":"GET","path":"/orders/42","status":200,"durationMs":3.104,"requestId":"3f9a1c2b"}
{"time":"2026-12-17T10:07:01.877Z","level":"INFO","logger":"com.example.shop.orders.OrdersService","thread":"virtual-41","message":"Placed order 43","requestId":"3f9a1c2b","total":1200}
{"time":"2026-12-17T10:07:02.010Z","level":"ERROR","logger":"dev.blackmarlin.http","thread":"virtual-44","message":"Unhandled error on GET /payments/7","requestId":"9c01d2e7","error":{"type":"java.lang.NullPointerException","message":"Cannot invoke \"Payment.amount()\" because \"p\" is null","stack":"java.lang.NullPointerException: ...\n\tat ..."}}
```

Pick it when you create the project, or change it any time:

```bash
marlin new shop-api --log-format json     # or text, the default; the wizard asks too
```

```yaml
marlin:
  log:
    format: json      # text or json
```

The setting is an ordinary config key, so a common split is text in `application.yml` and
`format: json` in `application-prod.yml`. `MARLIN_LOG_FORMAT=json` sets it from the environment,
from the first line the app logs; `application.yml` takes effect when the app starts listening.

In JSON:

- Every line has `time` (UTC, milliseconds), `level`, `logger` and `message`. Lines logged during a
  request have its `requestId`, and lines logged by a thread have `thread`.
- SLF4J key-values become fields: `addKeyValue("total", 1200)` gives `"total":1200`. Numbers and
  booleans stay numbers and booleans; anything else is its `toString()`. A key that clashes with a
  standard field is written as `kv.<key>`.
- Request lines add `method`, `path`, `status`, `durationMs` and, for a 4xx, `detail`.
- Exceptions are an `error` object with the full stack trace, nothing folded.
- Messages with newlines stay on one line, escaped.

## Writing logs

Use the SLF4J API. marlin-logging is its backend, so there's nothing to configure:

```java
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Injectable
public class OrdersService {

    private static final Logger log = LoggerFactory.getLogger(OrdersService.class);

    private final Orders orders;   // the orders repository

    public OrdersService(Orders orders) {
        this.orders = orders;
    }

    public Order place(PlaceOrderRequest request) {
        Order order = orders.insert(...);
        log.info("Placed order {}", order.id());
        // Key-value pairs print after the message: total=1200
        log.atInfo().addKeyValue("total", order.total()).log("Placed order {}", order.id());
        return order;
    }
}
```

Pass an exception as the last argument to print its stack trace: `log.warn("Retrying {}", id, e)`.

A value that's costly to build can be passed as a supplier, which runs only when the level is on:
`log.atDebug().addArgument(() -> cart.summary()).log("Cart {}")`. A disabled call costs a
comparison, so leaving `debug` lines in hot code is fine.

`marlin g` writes the logger for you with `--log`: `marlin g res orders --log` gives the
controller, service and repository each a `log`, and `marlin g s payments --log` gives one to the
service. Records, enums, interfaces, modules and exceptions don't get one.

Why not an annotation such as Lombok's `@Slf4j`? An annotation processor can only add new files.
It can't add a field to a class you wrote; Lombok does that by changing javac's internals, which
Black Marlin doesn't do. The logger stays one line you can read, in the class that uses it. A
shared `logger` from a static import was also considered and declined (ADR 0049):
it would have to find the calling class before checking the level, which makes every disabled
call slower.

Logs from Black Marlin, the JDK, java.util.logging and libraries that use SLF4J (HikariCP,
Flyway, Testcontainers) all print in the same format. Don't add Logback or another SLF4J backend:
SLF4J would warn about two backends and pick one of them.

## Request lines and request ids

`.use(Middlewares.requestLogger())`, which new projects have in `Main`, prints one line per
request. The line shows the status the client actually got, including for requests that threw.
A 4xx line ends with the problem detail, so you can see why a request failed without opening the
response.

Every response carries an `X-Request-Id` header. A plausible id sent by the client or a proxy is
kept; otherwise Black Marlin makes one. Warnings and errors logged during a request end with
`req <id>`, and so does the request line of a 5xx, so you can find the error behind a 500.

Security events, such as sign-ins, denied requests and role changes, go to the
`dev.blackmarlin.audit` logger with their fields (`action`, `outcome`, `actor`, `target`, `ip`).
Send that logger somewhere longer-lived than the console with an `AuditSink`; see
[Audit events](../security/audit-events.md).

## Stack traces

A stack trace shows the frame that threw and every frame from your code, which is any class in
the package of your root module. Library and framework frames are folded into a count. Set
`MARLIN_LOG_FRAMES=all` to see every frame.

## Settings

Set these in `application.yml`, or as environment variables such as `MARLIN_LOG_LEVEL=debug`.
System properties (`-Dmarlin.log.level=debug`) take priority over both.

```yaml
marlin:
  log:
    level: info            # trace, debug, info, warn, error or off
    levels:                # per logger name prefix
      com.example.shop.payments: debug
      com.zaxxer.hikari: warn
    format: text           # text or json
    color: auto            # auto, always or never (text only)
    frames: yours          # yours or all (text only)
```

`auto` colour means: colour on a terminal, none when output goes to a file or pipe. It also
follows the [`NO_COLOR`](https://no-color.org) and `FORCE_COLOR` conventions. `marlin dev` runs
your app on the terminal, so it gets colour. `./gradlew run` and some IDE consoles aren't
terminals, so set `MARLIN_LOG_COLOR=always` there.

The app's config is read when it starts listening. Before that, logging follows only system
properties and environment variables.

Some libraries log routine detail at INFO. Flyway (`org.flywaydb`) and Testcontainers
(`org.testcontainers`, `tc`, `com.github.dockerjava`) are set to `warn` unless you give them, or a
package above them, a level of your own. Black Marlin logs one summary line instead: a migration
summary, or the Postgres container it started for tests.

## Production

Logs go to standard output, which suits containers and process managers. Use JSON when a
collector reads them. Health probes (`/health/*`) and the Dev UI's own requests (`/_marlin/api/*`) log at DEBUG, so they don't fill the log.
