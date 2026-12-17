---
title: Logging
---

# Logging

New projects include `marlin-logging`, which prints one line per event in aligned columns:

```text
  ◆ Black Marlin 0.1.0  ·  shop-api  ·  ready in 182 ms

    listening  http://127.0.0.1:8080
    docs       http://127.0.0.1:8080/docs
    dev ui     http://127.0.0.1:8080/_marlin
    profile    dev
    routes     9 routes · modules style · jdk engine on virtual threads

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

## Writing logs

Use the SLF4J API. marlin-logging is its backend, so there's nothing to configure:

```java
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Injectable
public class OrdersService {

    private static final Logger log = LoggerFactory.getLogger(OrdersService.class);

    public Order place(PlaceOrderRequest request) {
        Order order = repository.save(...);
        log.info("Placed order {}", order.id());
        // Key-value pairs print after the message: total=1200
        log.atInfo().addKeyValue("total", order.total()).log("Placed order {}", order.id());
        return order;
    }
}
```

Pass an exception as the last argument to print its stack trace: `log.warn("Retrying {}", id, e)`.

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
    color: auto            # auto, always or never
    frames: yours          # yours or all
```

`auto` colour means: colour on a terminal, none when output goes to a file or pipe. It also
follows the [`NO_COLOR`](https://no-color.org) and `FORCE_COLOR` conventions. `marlin dev` runs
your app on the terminal, so it gets colour. `./gradlew run` and some IDE consoles aren't
terminals, so set `MARLIN_LOG_COLOR=always` there.

The app's config is read when it starts listening. Before that, logging follows only system
properties and environment variables.

## Production

Logs go to standard output, which suits containers and process managers. Structured JSON
output for production is on the roadmap, built from the same events.
