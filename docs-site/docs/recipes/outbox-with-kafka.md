---
title: The outbox with Kafka
description: Save an order and publish its event in one Postgres transaction, so consumers never hear about an order that wasn't saved, and handle each event once even when Kafka delivers it twice.
---

# The outbox with Kafka

When a service saves something and tells other services about it, the two have to agree. If the
event goes out and the save then rolls back, consumers act on an order that doesn't exist. If
the save commits and the app crashes before it publishes, they never hear about it. The
transactional outbox fixes both: the event is written to a table in the same transaction as
the order, and sent to Kafka after the commit.

This recipe builds an orders service. Placing an order saves it, publishes `OrderPlaced` and
takes the stock, in one transaction. An invoicing consumer bills each order once, however many
times Kafka delivers the event. The tests run against Postgres and Kafka in Docker, and without
a broker.

You'll use:

- `marlin add kafka`, which gives Kafka a `DatabaseOutbox` on Postgres ([Kafka events](../microservices/kafka.md));
- `@Transactional` ([transactions](../overview/interceptors.md#transactions));
- `@Event`, `@Key` and `@Consumer`;
- `TestEvents` for tests without a broker.

## Create the app

```bash
marlin new orders --package com.example.orders --db postgres --features security
cd orders
marlin add kafka
marlin g res orders
marlin g event order-placed -p orders
marlin g consumer invoicing -p orders --event OrderPlaced
```

Because the app has Postgres, `marlin add kafka` writes the `marlin_outbox` migration and a
`KafkaModule` that gives Kafka the outbox:

```java title="src/main/java/com/example/orders/kafka/KafkaModule.java"
@Module(imports = DatabaseModule.class, exports = {Events.class, DatabaseOutbox.class})
public final class KafkaModule {

    @Provides
    static DatabaseOutbox outbox(Db db) {
        return new DatabaseOutbox(db);
    }

    @Provides
    static Events events(Config config, DatabaseOutbox outbox) {
        return Kafka.builder().fromConfig(config).outbox(outbox).build();
    }
}
```

## The event

The order's ID is the key, so every event about one order goes to the same partition and
arrives in the order it was sent:

```java title="src/main/java/com/example/orders/orders/event/OrderPlaced.java"
package com.example.orders.orders.event;

import dev.blackmarlin.kafka.Event;
import dev.blackmarlin.kafka.Key;
import dev.blackmarlin.validation.NotBlank;
import java.math.BigDecimal;
import java.util.UUID;

/** Sent once the order is saved. Keyed by the order, so its events stay in order. */
@Event("orders.placed")
public record OrderPlaced(
    @Key UUID orderId,
    @NotBlank String customer,
    BigDecimal total) {
}
```

## Place the order

The table holds the orders, the stock and the invoices:

```sql title="src/main/resources/db/migration/V2__create_orders.sql"
create table orders (
    id          uuid primary key,
    customer    varchar(200) not null,
    sku         varchar(64) not null,
    quantity    int not null,
    total       numeric(12, 2) not null,
    created_at  timestamp with time zone not null default now()
);

create table stock (
    sku        varchar(64) primary key,
    available  int not null check (available >= 0)
);

create table invoices (
    id          uuid primary key,
    order_id    uuid not null unique references orders (id),
    customer    varchar(200) not null,
    total       numeric(12, 2) not null,
    created_at  timestamp with time zone not null default now()
);
```

The service does all three steps in one `@Transactional` method:

```java title="src/main/java/com/example/orders/orders/service/OrdersService.java"
@Injectable
public class OrdersService {

    private final OrdersRepository orders;
    private final Db db;
    private final Events events;

    public OrdersService(OrdersRepository orders, Db db, Events events) {
        this.orders = orders;
        this.db = db;
        this.events = events;
    }

    /**
     * Saves the order, publishes OrderPlaced and takes the stock in one transaction.
     * The event waits in the outbox until the commit, so a rollback means it's not sent.
     */
    @Transactional
    public Order place(String customer, CreateOrderRequest request) {
        var total = request.unitPrice().multiply(BigDecimal.valueOf(request.quantity()));
        var order = orders.insert(
            Order.of(customer, request.sku(), request.quantity(), total));
        events.publish(new OrderPlaced(order.id(), customer, total));

        int taken = db.update("""
            update stock set available = available - ?
            where sku = ? and available >= ?""",
            request.quantity(), request.sku(), request.quantity());
        if (taken == 0) {
            throw HttpStatusException.conflict("There aren't " + request.quantity()
                + " of " + request.sku() + " in stock, so the order wasn't placed.");
        }
        return order;
    }

    public Order findById(UUID id) {
        return orders.findById(id).orElseThrow(() -> new OrderNotFoundException(id));
    }
}
```

Inside the transaction, `events.publish` doesn't talk to Kafka. It writes the event to
`marlin_outbox` and returns. When the method returns, the order, the stock change and the event
commit together, and the relay sends the event. When it throws, as it does here when the stock
runs out, all three roll back and nothing is sent.

That's why the event can be published before the stock is taken: nothing leaves the app until
the commit. The request is `record CreateOrderRequest(@NotBlank String sku, @Positive @Max(100)
int quantity, @NotNull @Positive BigDecimal unitPrice)`, and the controller passes the caller's
subject as the customer.

## Consume it once

Kafka delivers at least once. A consumer that crashes before committing its offset gets the
event again, and the relay can send an event twice if the app dies between Kafka's
acknowledgement and deleting the outbox row. So the consumer checks before it bills:

```java title="src/main/java/com/example/orders/orders/invoicing/InvoicingConsumer.java"
/** Bills each placed order once, however many times Kafka delivers its event. */
public class InvoicingConsumer {

    private static final Logger log = LoggerFactory.getLogger(InvoicingConsumer.class);

    private final InvoicesRepository invoices;

    public InvoicingConsumer(InvoicesRepository invoices) {
        this.invoices = invoices;
    }

    @Consumer
    public void on(OrderPlaced event, EventContext context) {
        if (invoices.existsByOrderId(event.orderId())) {
            log.info("Order {} is invoiced already; skipped {}",
                event.orderId(), context.id());
            return;
        }
        var invoice = Invoice.forOrder(event.orderId(), event.customer(), event.total());
        invoices.insert(invoice);
    }
}
```

The check is enough because events with one key are handled one after another, on one
partition. The `unique` constraint on `invoices.order_id` (and `@Unique` on the record) is the
backstop: a second insert would fail, retry, find the invoice and skip.

```java title="src/main/java/com/example/orders/orders/invoicing/Invoice.java"
/** One per order: the unique order_id keeps a redelivered event from billing twice. */
@Table("invoices")
public record Invoice(
    @Id UUID id,
    @Unique UUID orderId,
    String customer,
    BigDecimal total,
    @CreatedAt Instant createdAt) {

    public static Invoice forOrder(UUID orderId, String customer, BigDecimal total) {
        return new Invoice(null, orderId, customer, total, null);
    }
}
```

`InvoicesRepository` declares `findByOrderId` and `existsByOrderId`. Register the consumer and
both repositories in `OrdersModule`, which imports `KafkaModule`. `marlin topics` shows the
wiring:

```text
TOPIC          EVENT        KEY      CONSUMERS
orders.placed  OrderPlaced  orderId  InvoicingConsumer.on
```

## Test it through Kafka

Tests start Postgres and Kafka (`apache/kafka-native`) in Docker, once for the whole run, and
the test profile creates the topics. This test places an order over HTTP and waits for the
consumer to write the invoice:

```java title="src/test/java/com/example/orders/orders/OrdersKafkaTest.java"
package com.example.orders.orders;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.orders.AppModule;
import com.example.orders.orders.entity.Order;
import com.example.orders.orders.invoicing.Invoice;
import com.example.orders.orders.invoicing.InvoicesRepository;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Postgres and Kafka run in Docker: the event goes through the outbox and the broker. */
@MarlinTest(AppModule.class)
class OrdersKafkaTest {

    static void stock(Db db, String sku, int available) {
        db.update("""
            insert into stock (sku, available) values (?, ?)
            on conflict (sku) do update set available = excluded.available""",
            sku, available);
    }

    static Invoice awaitInvoice(InvoicesRepository invoices, UUID orderId)
            throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (Instant.now().isBefore(deadline)) {
            Optional<Invoice> invoice = invoices.findByOrderId(orderId);
            if (invoice.isPresent()) {
                return invoice.get();
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Order " + orderId + " wasn't invoiced in 20 seconds");
    }

    @Test
    void aPlacedOrderIsInvoicedThroughKafka(TestClient client, Db db,
            InvoicesRepository invoices) throws Exception {
        stock(db, "MUG-01", 10);
        var placed = client.as(TestUser.of("ada"))
            .post("/orders", Map.of("sku", "MUG-01", "quantity", 2, "unitPrice", "12.5"));
        assertEquals(201, placed.status(), placed.body());
        Order order = placed.json(Order.class);

        Invoice invoice = awaitInvoice(invoices, order.id());
        assertEquals("ada", invoice.customer());
        assertEquals(0, new BigDecimal("25.00").compareTo(invoice.total()));
    }

    @Test
    void anOrderWithoutStockIsntSaved(TestClient client, Db db) {
        stock(db, "TEE-02", 1);
        var refused = client.as(TestUser.of("ada"))
            .post("/orders", Map.of("sku", "TEE-02", "quantity", 3, "unitPrice", "20"));
        assertEquals(409, refused.status(), refused.body());

        long saved = db.queryOne("select count(*) from orders where sku = ?",
            row -> row.getLong(1), "TEE-02").orElseThrow();
        assertEquals(0, saved);
    }
}
```

## Test the transaction without a broker

`TestEvents` stands in for Kafka. It keeps an event when its transaction commits and drops it
when it rolls back, as the outbox does, and `deliver()` runs the consumers on the test's thread:

```java title="src/test/java/com/example/orders/orders/OrdersEventsTest.java"
/** No broker: TestEvents keeps what each commit published and delivers it on demand. */
class OrdersEventsTest {

    static final TestEvents events = new TestEvents();
    static TestApp app;

    @BeforeAll
    static void start() {
        app = TestApp.builder(AppModule.class)
            .property("marlin.test.kafka.enabled", "false")
            .override(Events.class, events)
            .start();
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    @BeforeEach
    void clear() {
        events.clear();
    }

    @Test
    void aRolledBackOrderPublishesNothing() {
        OrdersKafkaTest.stock(app.get(Db.class), "CAP-03", 0);
        var request = new CreateOrderRequest("CAP-03", 1, new BigDecimal("15"));

        var refused = assertThrows(HttpStatusException.class,
            () -> app.get(OrdersService.class).place("ada", request));
        assertEquals(409, refused.status());
        events.assertNothingPublished();
    }

    @Test
    void aRedeliveredEventBillsOnce() throws Exception {
        OrdersKafkaTest.stock(app.get(Db.class), "MUG-01", 10);
        var request = new CreateOrderRequest("MUG-01", 1, new BigDecimal("12.50"));
        var order = app.get(OrdersService.class).place("ada", request);

        OrderPlaced placed = events.assertPublished(OrderPlaced.class,
            e -> e.orderId().equals(order.id()));
        events.publish(placed);                     // Kafka delivering it a second time
        assertEquals(2, events.deliver());

        long invoices = app.get(Db.class).queryOne(
            "select count(*) from invoices where order_id = ?",
            row -> row.getLong(1), order.id()).orElseThrow();
        assertEquals(1, invoices);
    }
}
```

The second test publishes the same event again, as Kafka might, and checks there's one invoice.
The consumer logs the skipped one:

```text
INFO  orders.invoicing.InvoicingConsumer  Order 01a2b6ab-7086-7080-b516-7157ac6aa876 is
                                          invoiced already; skipped orders.placed/0/1
```

## Seeing the outbox

- `/health` has an `outbox` check with the events waiting, the age of the oldest, and the
  parked ones. It stays up while Kafka is away, because holding events until Kafka is back is
  the outbox's job.
- The Dev UI's Events section shows the outbox, each consumer's lag, and the dead letters, with
  **Retry** and **Remove** for parked events.
- The metric to alert on is `kafka.outbox.oldest`, in seconds: it grows when the relay can't
  send.

## Coming from Spring or NestJS

| You might use | Here |
| --- | --- |
| An outbox table, a poller and Debezium, or Spring Modulith's event publication registry | `DatabaseOutbox`, which `marlin add kafka` sets up |
| `@TransactionalEventListener(phase = AFTER_COMMIT)` then `KafkaTemplate.send` | `events.publish` inside `@Transactional` |
| `@KafkaListener(topics = "orders.placed")` | `@Consumer` on a method taking `OrderPlaced` |
| NestJS `@EventPattern('orders.placed')` with `ClientKafka` | `@Consumer`, with the topic from the record's `@Event` |
| An embedded Kafka or Testcontainers set up by hand | Kafka in Docker for every test, or `TestEvents` |

## When it fails

- **Publishing in a transaction without an outbox** throws rather than send an event that a
  rollback can't take back: "events.publish(OrderPlaced) ran inside a transaction, and Kafka has
  no outbox, so the event would go out even if the transaction rolled back. Give Kafka an outbox
  in the same database in KafkaModule: .outbox(new DatabaseOutbox(db)) ..."
- **Kafka is down.** Orders are still placed. Events wait in `marlin_outbox`, the relay tries
  again with a backoff, and `kafka.outbox.oldest` grows.
- **Kafka refuses an event,** such as one larger than the topic allows. It's parked and the
  relay goes on with the rest. Retry or remove it in the Dev UI, or with `DatabaseOutbox`'s
  `parked`, `retry` and `remove`.
- **The consumer throws.** The event is tried again after 1 s, then 2 s, up to three attempts,
  then sent to `orders.placed.dlt` with the error in its headers.
- **The stock runs out:** 409, "There aren't 3 of TEE-02 in stock, so the order wasn't placed."

## Related pages

- [Kafka events](../microservices/kafka.md): publishing, consuming, retries and settings
- [Transactions](../overview/interceptors.md#transactions)
- [A workspace of three services](workspace-of-three-services.md): the event shared between
  services
- [Testing](../overview/testing.md)
