---
title: A workspace of three services
description: Three services in one repository - a catalog, orders and billing - that share an event library, call each other by name over HTTP, talk through Kafka, and run together with marlin dev.
---

# A workspace of three services

This recipe builds a small shop as three services in one [workspace](../fundamentals/workspaces.md):

- **catalog** knows the products and their prices;
- **orders** takes an order, asks the catalog for the price over HTTP, saves the order in its
  own Postgres database and publishes `OrderPlaced` to Kafka;
- **billing** consumes `OrderPlaced` and writes an invoice in its own database.

The services share one record, `OrderPlaced`, through a library. orders finds catalog by name,
not by URL, so the same code runs on your machine, in Docker Compose and in Kubernetes.
`marlin dev` runs all three with one command.

```text
orders  ── HTTP, service: catalog ──▶  catalog    asks for the price
orders  ── Kafka, orders.placed ────▶  billing    writes the invoice
```

## Create the workspace

```bash
marlin new shop --workspace --package com.acme --apps catalog,orders,billing
cd shop
marlin add postgres kafka --project orders,billing
```

The apps get ports 6275, 6276 and 6277 in dev. Each app that needs a database or Kafka gets
its own connection settings, migrations and health checks, so one service can change its schema
without the others.

## Share the event in a library

Event records the services share go in a library:

```bash
marlin g library events --into orders,billing
cd libs/events
marlin g event order-placed --topic orders.placed
```

`--into` makes both apps depend on the library. `marlin g library` also writes an example
module and service; this library holds only records, so delete `EventsModule` and
`EventsService` and take `EventsModule` out of the two `AppModule`s. `marlin g event` in a
library adds the one dependency the record needs to compile:

```kotlin title="libs/events/build.gradle.kts"
compileOnly("dev.blackmarlin:marlin-kafka") // marlin:kafka-events
```

The library doesn't connect to Kafka. The apps that publish and consume the event already have
marlin-kafka from `marlin add kafka`.

```java title="libs/events/src/main/java/com/acme/events/event/OrderPlaced.java"
package com.acme.events.event;

import dev.blackmarlin.kafka.Event;
import dev.blackmarlin.kafka.Key;
import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Positive;
import java.math.BigDecimal;
import java.util.UUID;

/** Published by orders when an order is saved; billing consumes it. */
@Event("orders.placed")
public record OrderPlaced(
    @Key UUID orderId,
    @NotBlank String customer,
    @NotBlank String sku,
    @Positive int quantity,
    BigDecimal total) {
}
```

## catalog

`marlin g co products` in `apps/catalog` writes the controller; the service beside it holds
the two products:

```java title="apps/catalog/src/main/java/com/acme/catalog/products/service/ProductsService.java"
/** The products for sale. A real catalog would keep them in its own database. */
@Injectable
public class ProductsService {

    public record Product(String sku, String name, BigDecimal price) {
    }

    private static final Map<String, Product> PRODUCTS = Map.of(
        "MUG-01", new Product("MUG-01", "Enamel mug", new BigDecimal("12.50")),
        "TEE-02", new Product("TEE-02", "Logo T-shirt", new BigDecimal("20.00")));

    public Optional<Product> find(String sku) {
        return Optional.ofNullable(PRODUCTS.get(sku));
    }
}
```

```java title="apps/catalog/src/main/java/com/acme/catalog/products/controller/ProductsController.java"
@Public
@Controller("/products")
public class ProductsController {

    private final ProductsService products;

    public ProductsController(ProductsService products) {
        this.products = products;
    }

    @Get("/{sku}")
    public Product find(@Param String sku) {
        return products.find(sku)
            .orElseThrow(() -> HttpStatusException.notFound("No product has SKU " + sku));
    }
}
```

## orders calls catalog by name

In `apps/orders`, `marlin g client catalog` sees that `catalog` is an app of this workspace,
so the client names the service instead of a URL:

```yaml title="apps/orders/src/main/resources/application.yml"
  clients:
    catalog:
      service: catalog
      timeout: 10s
      retries: 2
```

```yaml title="apps/orders/src/main/resources/application-test.yml"
  discovery:
    services:
      # Tests don't run catalog. One that calls it points this at a StubServer.
      catalog: [http://localhost:6275]
```

`marlin dev` tells each app where the others run. In Kubernetes, `catalog` is the Service that
`marlin add kubernetes` writes for that app. Tests don't run catalog, so the test profile gives
an address, and a test that calls catalog points it at a `StubServer`.

Replace the example calls in the client with the one route orders needs:

```java title="apps/orders/src/main/java/com/acme/orders/catalog/client/CatalogClient.java"
/** The catalog app, found by name (marlin.clients.catalog.service). */
@HttpClient("catalog")
public interface CatalogClient {

    record Product(String sku, String name, BigDecimal price) {
    }

    /** Empty when the catalog answers 404. */
    @Get("/products/{sku}")
    Optional<Product> product(@Param String sku);
}
```

`marlin g res orders` writes the rest of the resource. The service prices the order, saves it
and publishes the event in one transaction, so the event goes through the
[outbox](outbox-with-kafka.md) and is sent only if the order is saved:

```java title="apps/orders/src/main/java/com/acme/orders/orders/service/OrdersService.java"
@Injectable
public class OrdersService {

    private final OrdersRepository orders;
    private final CatalogClient catalog;
    private final Events events;

    public OrdersService(OrdersRepository orders, CatalogClient catalog, Events events) {
        this.orders = orders;
        this.catalog = catalog;
        this.events = events;
    }

    /** Prices the order from the catalog, then saves and publishes it in one go. */
    @Transactional
    public Order place(CreateOrderRequest request) {
        var product = catalog.product(request.sku()).orElseThrow(() -> HttpStatusException
            .badRequest("The catalog has no product " + request.sku() + "."));
        var total = product.price().multiply(BigDecimal.valueOf(request.quantity()));
        var order = orders.insert(
            Order.of(request.customer(), request.sku(), request.quantity(), total));
        events.publish(new OrderPlaced(order.id(), order.customer(), order.sku(),
            order.quantity(), order.total()));
        return order;
    }

    public Order findById(UUID id) {
        return orders.findById(id).orElseThrow(() -> new OrderNotFoundException(id));
    }
}
```

A 404 from catalog is an empty `Optional`, so the order is refused with a 400. Any other error,
such as catalog being down, fails the call, and the request gets a 502. `OrdersModule` lists
`CatalogClient` with its providers and imports `KafkaModule`.

## billing consumes it

In `apps/billing`, `marlin g consumer invoicing --event OrderPlaced` finds the record in
`libs/events`, the library billing uses, and imports it from there. The consumer writes one
invoice per order:

```java title="apps/billing/src/main/java/com/acme/billing/invoicing/consumer/InvoicingConsumer.java"
/** Bills each order the orders app publishes, once. */
public class InvoicingConsumer {

    private final InvoicesRepository invoices;

    public InvoicingConsumer(InvoicesRepository invoices) {
        this.invoices = invoices;
    }

    @Consumer
    public void on(OrderPlaced event) {
        if (!invoices.existsByOrderId(event.orderId())) {
            var invoice =
                Invoice.forOrder(event.orderId(), event.customer(), event.total());
            invoices.insert(invoice);
        }
    }
}
```

`Invoice` is a `@Table("invoices")` record with a `@Unique UUID orderId`, and
`InvoicesController` serves `GET /invoices/by-order/{orderId}`.

## Run all three

At the workspace's root, with Postgres and Kafka running (`marlin add docker` writes a
`compose.yaml` for them; `docker compose up -d` starts them):

```bash
marlin dev
```

```text
Running 3 services from /home/me/shop:
  billing  http://localhost:6277
  catalog  http://localhost:6275
  orders   http://localhost:6276
Clients with `service: <name>` find these by name.
billing | 10:15:20.534  INFO  marlin.migrations  Applied 2 migrations
                                                 (V1 marlin outbox, V2 create invoices)
catalog |   ◆ Black Marlin 0.1.0  ·  catalog
Watching each service's src/. Press Ctrl+C to stop.
billing | 10:15:21.683  INFO  marlin.kafka       Created Kafka topics orders.placed,
                                                 orders.placed.dlt
```

Each app also prints its own ready banner, cut here. Place an order, then read its invoice from billing:

```bash
curl -s -X POST localhost:6276/orders -H 'Content-Type: application/json' \
  -d '{"customer":"ada","sku":"MUG-01","quantity":2}'
curl -s localhost:6277/invoices/by-order/01a2b6c9-6fd9-7d0e-a3a6-1471a6c2ca0a
curl -s -X POST localhost:6276/orders -H 'Content-Type: application/json' \
  -d '{"customer":"ada","sku":"NOPE","quantity":1}'
```

The order, then its invoice, written by billing about a second later:

```json
{"id":"01a2b6c9-6fd9-7d0e-a3a6-1471a6c2ca0a","customer":"ada","sku":"MUG-01",
 "quantity":2,"total":25.00,"createdAt":"2026-12-27T09:16:24.578461Z"}
{"id":"01a2b6c9-72b4-7274-80da-a24a92a0e857",
 "orderId":"01a2b6c9-6fd9-7d0e-a3a6-1471a6c2ca0a","customer":"ada","total":25.00,
 "createdAt":"2026-12-27T09:16:25.309721Z"}
```

An order for a SKU the catalog doesn't have:

```json
{"type":"about:blank","title":"Bad Request","status":400,
 "detail":"The catalog has no product NOPE."}
```

The log shows each service's part, with its name in front:

```text
catalog | 10:16:24.377  GET   /products/MUG-01  200   48 ms
orders  | 10:16:24.427  POST  /orders           201  184 ms
billing | 10:16:26.074  GET   /invoices/by-order/01a2b6c9-…  200  8.7 ms
catalog | 10:16:26.104  GET   /products/NOPE    404  5.2 ms  No product has SKU NOPE.
orders  | 10:16:26.111  POST  /orders           400   14 ms  The catalog has no product
                                                              NOPE.
```

A change in one service rebuilds and restarts only that one, and a change in `libs/events`
restarts the apps that use it. `marlin services` shows who calls whom:

```text
3 services in /home/me/shop:

  billing  http://localhost:6277   billing/
  catalog  http://localhost:6275   catalog/
  orders   http://localhost:6276   orders/   calls catalog
```

`marlin topics` shows where each event is declared and who consumes it:

```text
TOPIC          DECLARED IN                CONSUMED BY
orders.placed  libs/events (OrderPlaced)  billing: InvoicingConsumer.on
```

## Test each service alone

Each app's tests start only that app. orders replaces catalog with a `StubServer` and Kafka with
`TestEvents`; its Postgres runs in Docker:

```java title="apps/orders/src/test/java/com/acme/orders/orders/controller/OrdersControllerTest.java"
/** The catalog is a StubServer and Kafka is TestEvents; Postgres runs in Docker. */
class OrdersControllerTest {

    static TestApp start(StubServer catalog, TestEvents events) {
        return TestApp.builder(AppModule.class)
            .property("marlin.discovery.services.catalog", catalog.url())
            .property("marlin.test.kafka.enabled", "false")
            .override(Events.class, events)
            .start();
    }

    @Test
    void anOrderIsPricedByTheCatalogAndPublished() {
        var events = new TestEvents();
        try (StubServer catalog = StubServer.start();
             TestApp app = start(catalog, events)) {
            catalog.on("GET", "/products/{sku}")
                .reply(200, Map.of("sku", "MUG-01", "name", "Mug", "price", 12.50));

            var placed = app.client().post("/orders",
                Map.of("customer", "ada", "sku", "MUG-01", "quantity", 2));
            assertEquals(201, placed.status(), placed.body());
            Order order = placed.json(Order.class);
            assertEquals(0, new BigDecimal("25.00").compareTo(order.total()));

            var event = events.assertPublished(OrderPlaced.class,
                e -> e.orderId().equals(order.id()));
            assertEquals(2, event.quantity());
        }
    }

    @Test
    void anUnknownProductIsA400AndNothingIsPublished() {
        var events = new TestEvents();
        try (StubServer catalog = StubServer.start();
             TestApp app = start(catalog, events)) {
            catalog.on("GET", "/products/{sku}").reply(404);

            var refused = app.client().post("/orders",
                Map.of("customer", "ada", "sku", "NOPE", "quantity", 1));
            assertEquals(400, refused.status(), refused.body());
            events.assertNothingPublished();
        }
    }

    @Test
    void aCatalogOutageIsA502() {
        var events = new TestEvents();
        try (StubServer catalog = StubServer.start();
             TestApp app = start(catalog, events)) {
            catalog.on("GET", "/products/{sku}").reply(503);

            var failed = app.client().post("/orders",
                Map.of("customer", "ada", "sku", "MUG-01", "quantity", 1));
            assertEquals(502, failed.status(), failed.body());
            events.assertNothingPublished();
        }
    }
}
```

billing's test delivers the event twice, as Kafka may, and reads one invoice:

```java title="apps/billing/src/test/java/com/acme/billing/invoicing/consumer/InvoicingConsumerTest.java"
/** TestEvents stands in for Kafka and delivers the event as orders publishes it. */
class InvoicingConsumerTest {

    @Test
    void billsAnOrderOnceWhenItsEventArrivesTwice() throws Exception {
        TestEvents events = new TestEvents();
        try (TestApp app = TestApp.builder(AppModule.class)
                 .property("marlin.test.kafka.enabled", "false")
                 .override(Events.class, events)
                 .start()) {
            var placed = new OrderPlaced(UUID.randomUUID(), "ada", "MUG-01", 2,
                new BigDecimal("25.00"));
            events.publish(placed);
            events.publish(placed);
            assertEquals(2, events.deliver());

            var invoice = app.client().get("/invoices/by-order/" + placed.orderId());
            assertEquals(200, invoice.status(), invoice.body());
            assertEquals("ada", invoice.json(Invoice.class).customer());
        }
    }
}
```

`marlin test` at the root runs every project's tests; `marlin test --project orders` runs one.

## Ship it

- `marlin add docker` at the root writes a Dockerfile per app and one `compose.yaml` with one
  Postgres (a database per app), one Kafka and the three apps, each finding the others by name.
- `marlin add kubernetes` writes each app's manifests. `service: catalog` resolves to the
  `catalog` Service, with nothing more to set.
- `marlin add github-actions` writes one pipeline that tests every project and builds an image
  per app.

See [Workspaces](../fundamentals/workspaces.md#docker-images-and-kubernetes) for the details.

## Coming from Spring or NestJS

| You might use | Here |
| --- | --- |
| A Gradle or Maven multi-module build with a shared `common` module | A workspace: `apps/`, `libs/`, one build |
| Nx or the NestJS monorepo mode with `libs/` | `marlin g library events --into orders,billing` |
| Spring Cloud LoadBalancer or Eureka with `lb://catalog` | `service: catalog`, resolved by `marlin dev`, Consul or Kubernetes |
| Docker Compose by hand to run the services locally | `marlin dev`, one log stream with each service's name |
| WireMock for the other service in tests | `StubServer` |

## When it fails

- **orders can't find catalog** stops orders at startup: "The catalog client calls the service
  catalog, but nothing says where it runs. List its addresses in
  marlin.discovery.services.catalog (such as `[http://localhost:8081]`), add a discovery module
  such as marlin-consul, or run in Kubernetes, where catalog is the Service's name."
- **catalog is down while orders runs:** placing an order answers 502, and nothing is published.
- **A consumer's event isn't in the app or its libraries:** `marlin g consumer` says "no @Event
  record named OrderShipped in src/main/java or the libraries this app uses (libs/events)".
- **The invoice isn't there yet:** `GET /invoices/by-order/{id}` answers 404 "Order … isn't
  invoiced yet." until billing has consumed the event. If Kafka is down, orders still takes
  orders; the outbox sends their events once Kafka is back.

## Related pages

- [Workspaces and libraries](../fundamentals/workspaces.md)
- [Service discovery](../microservices/service-discovery.md)
- [HTTP client](../techniques/http-client.md)
- [The outbox with Kafka](outbox-with-kafka.md)
- [Kafka events](../microservices/kafka.md)
