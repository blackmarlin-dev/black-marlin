---
title: Logging
---

# Logging

Every new project includes `marlin-logging`, the SLF4J backend that prints one line per event in
aligned columns, or one JSON object per line for a log collector. There's nothing to set up:
write logs with SLF4J, and requests, errors and Black Marlin's own events print in the same
format.

```text
  ◆ Black Marlin 0.1.0  ·  shelf  ·  ready in 1900 ms

    listening  http://127.0.0.1:6275
    docs       http://127.0.0.1:6275/docs
    dev ui     http://127.0.0.1:6275/_marlin
    profile    dev
    routes     37 routes · modules style · helidon engine on virtual threads

02:57:43.755  GET     /hello/ada                200    6.5 ms
02:57:43.952  POST    /auth/sign-in             200     72 ms
02:57:43.988  INFO    bookmarks.service.BookmarksService  Saved bookmark
              01a2b537-d1ac-7991-b97d-cf5691186147  host=openjdk.org
02:57:43.990  POST    /bookmarks                          201     15 ms
02:57:44.012  POST    /bookmarks                          400    3.2 ms   2 fields are
              invalid: url, title
03:00:48.147  ERROR   marlin.http               Unhandled error on GET /hello/boom
              req ca1e4012
              NullPointerException: Cannot invoke "String.trim()" because "name" is null
                at com.example.shelf.hello.controller.HelloController.boom(
                  HelloController.java:26)
                … 41 more frames (MARLIN_LOG_FRAMES=all shows them)
03:00:48.158  GET     /hello/boom               500     13 ms   req ca1e4012
```

The lines are wrapped here to fit the page; in a terminal each event is one line.

On a terminal, levels and statuses are coloured: green for success, yellow for client errors and
warnings, red for server errors. Slow requests turn yellow after 500 ms and red after 2 s.

## Quick start

`marlin g` writes the logger for you with `--log`:

```bash
marlin g s reminders -p bookmarks --log
```

```text
Created src/main/java/com/example/shelf/bookmarks/service/RemindersService.java
Created src/test/java/com/example/shelf/bookmarks/service/RemindersServiceTest.java
Registered RemindersService in
  src/main/java/com/example/shelf/bookmarks/BookmarksModule.java (providers)
```

```java
package com.example.shelf.bookmarks.service;

import dev.blackmarlin.annotations.Injectable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Injectable
public class RemindersService {

    private static final Logger log = LoggerFactory.getLogger(RemindersService.class);

    public RemindersService() {
    }
}
```

`marlin g res orders --log` gives the controller, service and repository each a `log`. Records,
enums, interfaces, modules and exceptions don't get one.

## Writing logs

Use the SLF4J API. A message takes `{}` for its arguments, and key-value pairs print after it:

```java
package com.example.shelf.bookmarks.service;

import com.example.shelf.bookmarks.dto.CreateBookmarkRequest;
import com.example.shelf.bookmarks.entity.Bookmark;
import com.example.shelf.bookmarks.repository.BookmarksRepository;
import dev.blackmarlin.annotations.Injectable;
import java.net.URI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Injectable
public class BookmarksService {

    private static final Logger log = LoggerFactory.getLogger(BookmarksService.class);

    private final BookmarksRepository repository;

    public BookmarksService(BookmarksRepository repository) {
        this.repository = repository;
    }

    public Bookmark create(String ownerId, CreateBookmarkRequest request) {
        Bookmark saved = repository.insert(Bookmark.of(ownerId, request.url().trim(),
            request.title().trim(), request.note()));
        // Key-value pairs print after the message: host=openjdk.org
        log.atInfo().addKeyValue("host", URI.create(saved.url()).getHost())
            .log("Saved bookmark {}", saved.id());
        return saved;
    }
}
```

Pass an exception as the last argument to print its stack trace: `log.warn("Retrying {}", id, e)`.

A value that's costly to build can be passed as a supplier, which runs only when the level is on:
`log.atDebug().addArgument(() -> cart.summary()).log("Cart {}")`. A disabled call costs a
comparison, so leaving `debug` lines in hot code is fine.

Why not an annotation such as Lombok's `@Slf4j`? An annotation processor can only add new files.
It can't add a field to a class you wrote; Lombok does that by changing javac's internals, which
Black Marlin doesn't do. The logger stays one line you can read, in the class that uses it. A
shared `logger` from a static import was also considered and declined (ADR 0049):
it would have to find the calling class before checking the level, which makes every disabled
call slower.

Logs from Black Marlin, the JDK, java.util.logging and libraries that use SLF4J (HikariCP,
Flyway, Testcontainers) all print in the same format. Don't add Logback or another SLF4J backend:
SLF4J would warn about two backends and pick one of them.

## Text or JSON

Text, above, is for people reading a terminal. JSON writes one object per line, for log
collectors such as Loki, Elasticsearch, CloudWatch or Datadog. The two lines of the bookmark
above, spread out here to read:

```json
{"time": "2026-12-27T01:59:32.416Z", "level": "INFO",
 "logger": "com.example.shelf.bookmarks.service.BookmarksService",
 "thread": "[0x3220acbc 0x63e4581a] WebServer socket",
 "message": "Saved bookmark 01a2b539-793a-769f-9d13-6cfce6fff4ee",
 "requestId": "4700e9d0", "host": "openjdk.org"}
{"time": "2026-12-27T01:59:32.418Z", "level": "INFO",
 "logger": "dev.blackmarlin.requests", "message": "POST /bookmarks 201 13 ms",
 "method": "POST", "path": "/bookmarks", "status": 201, "durationMs": 12.951,
 "requestId": "4700e9d0"}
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
- Lines logged in traced work have `trace_id` and `span_id`, shared with the other services the
  action passed through; see [Distributed tracing](tracing.md).
- SLF4J key-values become fields: `addKeyValue("total", 1200)` gives `"total":1200`. Numbers and
  booleans stay numbers and booleans; anything else is its `toString()`. A key that clashes with a
  standard field is written as `kv.<key>`.
- Request lines add `method`, `path`, `status`, `durationMs` and, for a 4xx, `detail`.
- Exceptions are an `error` object with the full stack trace, nothing folded.
- Messages with newlines stay on one line, escaped.

## Request lines and request ids

`.use(Middlewares.requestLogger())`, which new projects have in `Main`, prints one line per
request. The line shows the status the client actually got, including for requests that threw.
A 4xx line ends with the problem detail, so you can see why a request failed without opening the
response.

Every response carries an `X-Request-Id` header. A plausible id sent by the client or a proxy is
kept; otherwise Black Marlin makes one. Warnings and errors logged during a request end with
`req <id>` and `trace=<trace id>`, and so does the request line of a 5xx, so you can find the
error behind a 500, here and in the services it called.

Security events, such as sign-ins, denied requests and role changes, go to the
`dev.blackmarlin.audit` logger with their fields (`action`, `outcome`, `actor`, `target`, `ip`).
Send that logger somewhere longer-lived than the console with an `AuditSink`; see
[Audit events](../security/audit-events.md).

## Stack traces

A stack trace shows the frame that threw and every frame from your code, which is any class in
the package of your root module. Library and framework frames are folded into a count, as in the
example at the top. Set `MARLIN_LOG_FRAMES=all` to see every frame.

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

Some libraries log routine detail at INFO. Flyway (`org.flywaydb`), Testcontainers
(`org.testcontainers`, `tc`, `com.github.dockerjava`), Helidon (`io.helidon`) and the Kafka
client (`org.apache.kafka`) are set to `warn` unless you give them, or a package above them, a
level of your own. Black Marlin logs one summary line instead: a migration
summary, or the Postgres container it started for tests.

## Production

Logs go to standard output, which suits containers and process managers. Use JSON when a
collector reads them. Health probes (`/health/*`) and the Dev UI's own requests (`/_marlin/api/*`) log at DEBUG, so they don't fill the log.

## Testing

Tests log in the same format. Gradle keeps each test's output in its report
(`build/reports/tests/test/index.html`), next to the test. To see less of it, set a level in
`application-test.yml`:

```yaml
marlin:
  log:
    level: warn
    levels:
      com.example.shelf: info    # your own lines, but not Black Marlin's
```

There's no helper that captures log lines for assertions: test what the code does, such as the
row it saved or the response it gave, rather than what it logged. Security events are the
exception; they're [audit events](../security/audit-events.md), which tests can collect with a sink of their own.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| Logback, through `spring-boot-starter-logging` | The built-in `Logger`, or nestjs-pino | `marlin-logging`, already in the project |
| `LoggerFactory.getLogger(...)`, or Lombok's `@Slf4j` | `new Logger(OrdersService.name)` | `LoggerFactory.getLogger(...)`; `marlin g --log` writes it |
| `logging.level.com.example=debug` | `logger: ['error', 'warn']` | `marlin.log.levels.com.example: debug` |
| `logging.structured.format.console=ecs` | pino's JSON output | `marlin.log.format: json` |
| Actuator's `/loggers` | | The Dev UI's Logs section, in dev |

## When it fails

**A format, level or setting that isn't one of the choices** stops the app as it starts:

```text
ConfigException: marlin.log.format must be text or json, but is 'logfmt'. Use text for
  readable console lines, or json for one JSON object per line.
ConfigException: marlin.log.level must be trace, debug, info, warn, error or off, but is
  'verbose'. Change it to one of those.
ConfigException: marlin.log.levels.com.example.shelf.bookmarks must be trace, debug,
  info, warn, error or off, but is 'loud'. Change it to one of those.
```

**Two SLF4J backends.** Adding Logback or Log4j next to marlin-logging makes SLF4J warn that it
found several providers and pick one. Remove the other backend from the build.

## Related pages

- [Audit events](../security/audit-events.md): sign-ins, denied requests and role changes
- [Ops](ops.md): metrics and traces, for what logs don't show
- [Dev mode](../fundamentals/dev-mode.md): the Dev UI's log view
- [Errors](../overview/errors.md): what callers see when a request fails
