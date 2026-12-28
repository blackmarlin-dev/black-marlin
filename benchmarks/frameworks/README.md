# Framework benchmark

The same five routes in Black Marlin, Spring Boot, Quarkus, NestJS (on Express and on Fastify)
and FastAPI. Each app reads the same Postgres and is written the way its framework's own guides
show.

```sh
benchmarks/frameworks/run.sh            # every app: about 15 minutes
benchmarks/frameworks/run.sh --smoke    # build, start and check every app without load
benchmarks/frameworks/run.sh --help     # choose apps, duration, connections, worker processes
```

Reports go to `results/`. Each one records the machine, runtime versions and settings.

## Routes

| Route | Work |
| --- | --- |
| `GET /plaintext` | `Hello, World!` as `text/plain` |
| `GET /json` | `{"message":"Hello, World!"}` |
| `POST /orders` | Parse and validate a JSON order (a customer and one to 50 lines), then answer 201 with a new UUID |
| `GET /db` | Read one random row of 10,000 through the framework's ORM or repository |
| `GET /queries?count=20` | Twenty such reads, one after another, in one request |

Before measuring an app, `run.sh` checks that it does the same work as the others:

- the bodies match, and so do their content types;
- an invalid order is rejected with 400 (422 in FastAPI);
- the rows have the same shape.

It checks again after the app's load, so an app that fell into a fast error mode is caught, and
under load only responses with the expected status count. An app that fails a check stops the run.

Each report also lists the headers every app adds to `/json`, beyond those HTTP needs. They show
work the bodies don't: Marlin answers with security headers and a request ID on every response,
which apps on other frameworks may not do, so a report shows who did which work.

## What is measured

- **First response:** time from launching the process to the first 200 from `/json`, and to the
  first 200 from `/db`. Each is the median of three starts.
- **Memory:** resident memory (RSS) when idle, at its peak under load, and after load. It is
  summed over every process of the app.
- **Requests per second and latency** (p50, p99, p99.9), from [oha](https://github.com/hatoo/oha).
  Each scenario runs a warm-up, then a measured run.
- **Requests per CPU-second:** requests answered, divided by the CPU time the app used during the
  measured run. It shows how much machine each framework needs for the same work, apart from how
  many cores it can use.
- **App size:** what ships besides the runtime (the JDK, Node or Python).

## Settings that keep it fair

- **One app at a time.** Each runs on the same machine as oha.
- **The same database.** Postgres runs in Docker. Every process gets a pool of 16 connections
  (`--pool`).
- **The same Java setup for the three JVM apps:** the same JDK and flags
  (`-Xmx512m -XX:+UseCompactObjectHeaders`). Without a heap limit the JVM sizes its heap from the
  machine's memory, which says more about the machine than the framework.
- **Node and Python run one process per physical core** (`--workers`), through `node:cluster` and
  uvicorn's workers. A single Node or Python process uses one core, while the JVM apps use all of
  them.
- **No request logging** anywhere.
- **Each stack's recommended production settings:**
  - Spring Boot runs on virtual threads, with open-in-view off.
  - FastAPI runs on uvloop and httptools, as uvicorn's `standard` extra installs them.
- **`marlin-aot` is the same Marlin app with Java's AOT cache** (JEP 483 and 515), trained the
  way the generated Dockerfile trains it: `--marlin.aot.train=true` with `-XX:AOTCacheOutput`,
  then started with `-XX:AOTCache`. It compares Marlin with and without the cache. Spring Boot and
  Quarkus can use the same JDK feature; they run here without it, as they ship by default. App
  size includes the cache file.

## Other suites (ADR 0088)

`--suite` runs other routes through the same harness: the same machine checks, one app at a time,
the same answers checked before load, and the same report. Each suite has its own entries; an
entry such as `marlin:typeorm` starts the app with `VARIANT=typeorm`.

```sh
benchmarks/frameworks/run.sh --suite data       # Marlin, Spring Boot, Quarkus, NestJS
benchmarks/frameworks/run.sh --suite queries    # marlin:typed, marlin:typeorm, NestJS
benchmarks/frameworks/run.sh --suite clients    # nine HTTP clients in four apps
```

The data and queries suites use 1,000 customers in ten countries and 100,000 orders, a quarter of them paid
(`schema.sql`, `orders.sql`).

**data**: marlin-data, Spring Data JPA (Hibernate), Hibernate ORM with Panache, and TypeORM, each
through its repository or active record:

| Route | Work |
| --- | --- |
| `GET /data/order` | One order by a random id |
| `GET /data/orders?status=PAID` | The 50 newest paid orders, by a derived finder or its equivalent |
| `POST /data/orders` | Validate a new order and insert it; the database gives the id |
| `PUT /data/order` | Read a random order, change its total, write it back |

- Before each app, `orders.sql` seeds the orders again, so each starts on the same rows.
- The list must be the 50 newest paid orders the seed made, with their totals.
- **Versions:** marlin-data, JPA and Panache check the version as they write. TypeORM's `save()`
  increments `@VersionColumn` but doesn't check it, and TypeORM has no write-time check, so its
  update does less work. Its versions also start at 1, not 0.
- TypeORM's `@CreateDateColumn` needs the column's `DEFAULT now()`, which the schema has, as
  TypeORM's migrations would write. The other three set the time themselves.

**queries**: the same two queries in marlin-data's typed builder (ADR 0085), its builder with
TypeORM's syntax (ADR 0086), and TypeORM's QueryBuilder:

| Route | Work |
| --- | --- |
| `GET /query/orders?country=NG` | Orders joined to customers: the 50 newest paid orders of customers in one country, with the customer's name |
| `GET /query/report?country=NG` | The 20 customers in one country who paid the most, with their order count and sum |

- Each app's answers must equal what `expected-queries.sql` gives straight from Postgres.
- TypeORM's `getRawMany()` returns ids, counts and sums as strings, as its docs show. The check
  compares them as numbers.

**clients**: each app answers a route by calling an upstream, the `engines` benchmark app on the
next port, and reading its JSON into a record or an object. The upstream runs on the same
machine, and its CPU isn't counted in the app's requests per CPU-second.

| Route | Work |
| --- | --- |
| `GET /client/json` | GET the upstream's `/json` and answer with it |
| `GET /client/order` | POST an order to the upstream's `/orders` and answer with the order it creates |

| Entry | Client |
| --- | --- |
| `marlin:http` | marlin-client's `Http` by hand |
| `marlin:interface` | a marlin-client `@HttpClient` interface |
| `spring-boot:rest-client` | `RestClient`, from Spring Boot's `RestClient.Builder` |
| `spring-boot:http-interface` | an `@HttpExchange` interface on `RestClient` |
| `spring-boot:rest-template` | `RestTemplate`, from `RestTemplateBuilder` |
| `quarkus` | Quarkus REST Client (`@RegisterRestClient`) |
| `nestjs:http-service` | `HttpService` from `@nestjs/axios` |
| `nestjs:axios` | an axios instance |
| `nestjs:undici` | undici's `request()` |

- Each client keeps its connections alive, as its defaults do. An app with several clients starts
  once for each, so only one client is warm at a time.
- marlin-client and Spring's clients run on the JDK's HttpClient: Spring Boot picks it when
  Apache HttpClient, Jetty and Reactor Netty aren't on the classpath, as here. Quarkus's REST
  Client runs on Vert.x. axios runs on Node's `http`, and undici on its own.
- marlin-client sends the request id and the W3C trace context on every call, as it does by
  default (ADR 0076). The others send neither.
- `RestTemplate` is deprecated for removal in Spring Framework 7. It's here because many apps
  still call it.

## Reading the numbers

These are laptop numbers. They compare frameworks on one machine and do not predict production.

- **The load generator shares the CPU with the app.**
- **On macOS, Postgres runs in a small Docker VM** (2 CPUs here). The database routes are partly
  bounded by it, so they show how each stack behaves under the same database limit, not how fast
  the database is.
- **Before publishing a number,** use documented hardware with nothing else running, as
  `benchmarks/README.md` asks.

## Building without the run script

| App | Build | Needs |
| --- | --- | --- |
| `marlin/` | `./gradlew :benchmarks:frameworks-marlin:installDist` | JDK 25 |
| `spring-boot/` | `./gradlew -p benchmarks/frameworks/spring-boot bootJar` (a standalone build) | JDK 25 |
| `quarkus/` | `./mvnw package` in `quarkus/` | JDK 25 (Quarkus's Gradle plugin needs Gradle 9.6; the repository uses 9.1) |
| `nestjs/` | `npm ci && npm run build` in `nestjs/` | Node 20+ |
| `fastapi/` | `python3 -m venv .venv && .venv/bin/pip install -r requirements.txt` in `fastapi/` | Python 3.10+ |
