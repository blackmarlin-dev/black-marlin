# 0088. Comparison suites: gateway, data, query builders and HTTP clients

**Status:** Built · **Date:** 2026-12-29 · **Builds on:** [0046](0046-performance-programme.md), [0018](0018-http-client-generated-on-java-net-http.md), [0066](0066-marlin-gateway.md), [0085](0085-typed-query-builder.md), [0086](0086-typeorm-style-query-builder.md)

## Context
`benchmarks/` already compares some of Marlin with other stacks:
- `frameworks/` runs the same routes in Marlin, Spring Boot, Quarkus, NestJS and FastAPI, one
  app at a time, and reads one row or twenty through each framework's ORM;
- `data/` runs marlin-data against hand-written SQL and Spring Data JPA in JMH;
- `gateway/` measures what a marlin-gateway adds over calling the app directly.

Four questions have no answer yet:
1. How do marlin-client's two styles (`Http` and `@HttpClient` interfaces) compare with Spring's
   `RestClient`, HTTP interfaces and `RestTemplate`, Quarkus' REST Client, and, in Node, NestJS'
   `HttpService`, axios and undici?
2. How do the two query builders (ADR 0085's typed builder and ADR 0086's TypeORM syntax)
   compare with TypeORM's QueryBuilder?
3. How does marlin-gateway compare with Spring Cloud Gateway?
4. How does marlin-data compare with Spring Data JPA, Quarkus' Panache and TypeORM on writes and
   lists, not only reads of one row?

The answers cross languages: JMH measures Java in process, but not Node. Measuring each stack the
same way means an app per stack doing the work behind an HTTP route, under the same load, which
is how `frameworks/` already works.

## Decision
Build all four before launch, on the harnesses that exist, with their rules:
- every app is written the way its own guides show;
- the harness checks that every app gives the same answers before and after its load;
- one app runs at a time, each waiting for the CPU to be back at full speed;
- the reports record the machine, the versions and whether the machine stayed at full speed;
- no numbers are published from a run that failed the machine check (ADR 0046).

### Phase 1: Spring Cloud Gateway in `gateway/`
Spring Cloud Gateway in both its servers, the reactive one on Netty (`gateway-server-webflux`)
and the servlet one (`gateway-server-webmvc`, on virtual threads), in front of the same upstream
as marlin-gateway, with one route to it. The run checks that each answers what the upstream
answers, then measures each the same way: plain text, JSON, a posted body and a 10 ms wait.

### Phase 2: the data path in `frameworks/`
`frameworks/run.sh --suite data` adds orders and customers to the benchmark database (100,000
orders, 1,000 customers) and four routes, each through the framework's repository or ORM: find
one order by a random id, the 50 newest paid orders, insert one, and read-change-write one with a
version check. Marlin, Spring Boot with Spring Data JPA, Quarkus with Panache, and NestJS with
TypeORM.

### Phase 3: query builders in `frameworks/`
`--suite queries`: the same two queries in ADR 0085's builder, ADR 0086's builder and TypeORM's
QueryBuilder. A join of orders to customers filtered and paged, and a report grouping paid orders
by customer with sums and counts. Results come back as the same JSON.

### Phase 4: HTTP clients in `frameworks/`
`--suite clients`: each app answers a route by calling an upstream (the `engines` benchmark
app) through one client: a GET of JSON and a POST of a JSON body, read into records. Every
client keeps its connections alive, as its defaults do:
- Marlin's `Http` and an `@HttpClient` interface;
- Spring's `RestClient`, an `@HttpExchange` interface and `RestTemplate`;
- Quarkus' REST Client;
- NestJS' `HttpService` (axios), axios on its own and undici.

An app with several clients starts once for each, so only one client is warm at a time.

## Not doing
- Publishing laptop numbers. The suites run anywhere, so contributors can check them. Numbers for
  the site come from documented hardware (`benchmarks/README.md`).
- Tuning one stack beyond its documented settings, unless all of them get the same tuning.
- Envoy, Kong and other gateways, MikroORM and Prisma: later, if users ask.

## Consequences
- Each comparison can be rerun by anyone with Docker, a JDK and Node.
- The `frameworks/` apps gain routes the default suite doesn't call, so its results don't change.
- CI's smoke runs cover the new suites, so the apps keep building and answering the same.

## As built

**Phase 1 (2026-12-29).** `benchmarks/gateway/spring-cloud-gateway` is a standalone Gradle build
(Spring Boot 4.2.1, Spring Cloud 2026.0.1) with one app per server, each configured as Spring
Cloud Gateway's reference shows: one route, `Path=/**`, to the upstream, under
`spring.cloud.gateway.server.webflux` or `.webmvc`. `run.sh --gateways` picks among `marlin`,
`spring-webflux` and `spring-webmvc`. The upstream is measured directly once, then each gateway
alone, with the same JVM options, after `guard_settle`. Each answer is compared with the
upstream's before load. The report adds requests per CPU-second of the gateway's process and its
RSS at the end.

**Phases 2 and 3 (2026-12-29).** `frameworks/run.sh --suite data|queries`, on the routes suite's
harness. An entry `app:variant` starts the app with `VARIANT` set, so Marlin's two builders run as
`marlin:typed` and `marlin:typeorm`, each started on its own. The Marlin app picks its builder
once, in a `@Provides` method, so requests don't branch on it.
- `schema.sql` adds customers and orders, and `orders.sql` seeds the orders again before each app
  of the data suite: updates change totals, and each app starts on the same rows.
- Expected answers: the data suite's list must be the seed's 50 newest paid orders. The queries
  suite's answers must equal `expected-queries.sql`, run in the same Postgres.
- What differs is in the README:
  - TypeORM's `save()` doesn't check `@VersionColumn` (TypeORM has no write-time version check),
    and its versions start at 1.
  - `@CreateDateColumn` needs the column's `DEFAULT now()`.
  - `getRawMany()` gives numbers as strings.
- marlin-data finds a relation from `customerId` only when `Customer` has a repository too,
  since relations come from the round's repository entities, so the Marlin app declares
  `Customers`.
- CI runs both suites with `--smoke`.

**Phase 4 (2026-12-29).** `--suite clients` starts the `engines` app as the upstream on the
port after the apps', and each entry once:
- `marlin:http` and `marlin:interface`;
- `spring-boot:rest-client`, `spring-boot:http-interface` and `spring-boot:rest-template`;
- `quarkus`;
- `nestjs:http-service`, `nestjs:axios` and `nestjs:undici`.

Each app picks its client once at startup (a `@Provides` or `@Bean` method, or a Nest factory
provider), so requests don't branch on it. The checks compare each route's answer with the
upstream's.

Found on the way:
- Spring Boot's `RestClient` runs on the JDK HttpClient here, as marlin-client does, since no other
  HTTP library is on the classpath.
- `RestTemplate` and `RestTemplateBuilder` are deprecated for removal in Spring Framework 7 and
  Spring Boot 4.2.
- marlin-client sends the request id and trace context on every call (ADR 0076), and the
  others don't. The README says so beside the results.

All four suites run on a laptop for checking. The numbers to publish wait for documented hardware.
