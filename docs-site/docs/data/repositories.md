---
title: Repositories
---

# Repositories

A repository is an interface. The build writes its implementation, with plain JDBC and the SQL in
constants you can read.

## Quick start

`marlin g repo` writes the interface and lists it in the module's providers:

```bash
marlin g repo orders -p orders
```

```text
Created src/main/java/com/example/shelf/orders/repository/OrdersRepository.java
Registered OrdersRepository in src/main/java/com/example/shelf/orders/OrdersModule.java
  (providers)
Registered DatabaseModule in src/main/java/com/example/shelf/orders/OrdersModule.java
  (imports)
```

Add the queries you need to the interface, such as `List<Order> findByStatus(Order.Status
status);` (see [queries](queries.md)), and inject it where you need it:

```java
package com.example.shelf.orders;

import com.example.shelf.orders.entity.Order;
import com.example.shelf.orders.repository.OrdersRepository;
import dev.blackmarlin.annotations.Injectable;
import java.util.List;
import java.util.UUID;

@Injectable
public class OrdersService {

    private final OrdersRepository orders;

    public OrdersService(OrdersRepository orders) {
        this.orders = orders;
    }

    public List<Order> unpaid() {
        return orders.findByStatus(Order.Status.NEW);
    }

    public Order pay(UUID id) {
        Order order = orders.getById(id);         // 404 when there's no such order
        return orders.update(new Order(order.id(), order.customerId(),
            order.customerEmail(), Order.Status.PAID, order.total(), order.version(),
            order.createdAt()));     // 409 when someone changed it since
    }
}
```

## The interface

```java
@Repository
public interface Orders extends CrudRepository<Order, UUID> {
}
```

List it in a module's providers, and import the module that provides `Db`:

```java
@Module(imports = DatabaseModule.class, providers = {OrdersService.class, Orders.class})
public final class OrdersModule {
}
```

## What every repository has

`CrudRepository` gives you:

| Method | Does |
| --- | --- |
| `findById(id)`, `getById(id)` | `Optional`, or a 404 naming the entity and id. |
| `findAllById(ids)`, `findAll()`, `findAll(Sort)`, `findAll(PageRequest)` | Lists, sorted by property name, or a `Page` with the total. |
| `count()`, `existsById(id)` | |
| `insert(row)`, `insertAll(rows)` | Returns the stored row (with id, timestamps, version). `insertAll` sends multi-row inserts, as many rows per statement as Postgres's parameter limit allows. |
| `update(row)` | Writes every column but the id, tenant and creation time. A stale `@Version` is a 409; a missing row is a 404. To write [only some columns](locks-and-updates.md#change-only-some-columns-dynamicupdate), use `update().set(...)`. |
| `upsert(row)` | Insert, or update when the id exists. |
| `deleteById(id)` | `true` when a row was deleted. |

Writes are explicit: there's no `save` that guesses between insert and update, and nothing
cascades to other tables. A unique, foreign-key or check violation becomes a 409 naming the
constraint. A duplicate in a unique index the record [declares](entities.md#indexes-and-unique-values) names
the field instead.

To see each repository method's SQL without opening the generated class, use the Dev UI's
[Data section](../fundamentals/dev-mode.md#entities-and-repositories).

## Transactions

Repository calls join the current transaction, so a `@Transactional` service method that calls
several repositories commits or rolls back all of them together. See
[transactions](../overview/interceptors.md#transactions).

## Coming next

MySQL and Oracle behind the same API, after the first release (ADR 0048). Then, in the order
ADR 0041 lists: aggregates, conditions on related rows and Postgres operators in `select()`;
pgvector; PostGIS points; typed calls to stored procedures; and composite primary keys. Until
then, a `@Query` does each of these, checked against Postgres when you run `marlin db sync`.

## Testing

```java
package com.example.shelf.orders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.example.shelf.AppModule;
import com.example.shelf.orders.entity.Customer;
import com.example.shelf.orders.entity.Order;
import com.example.shelf.orders.repository.CustomersRepository;
import com.example.shelf.orders.repository.OrdersRepository;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.testing.MarlinTest;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class OrdersWritesTest {

    @Test
    void aMissingRowIsNotFound(OrdersRepository orders) {
        UUID unknown = UUID.randomUUID();
        var error = assertThrows(HttpStatusException.class,
            () -> orders.getById(unknown));
        assertEquals(404, error.status());
    }

    @Test
    void aStaleCopyIsAConflict(OrdersRepository orders, CustomersRepository customers) {
        Customer ada = customers.insert(new Customer(null, "Ada", "GB-1816"));
        Order read = orders.insert(new Order(null, ada.id(), "ada@example.com",
            Order.Status.NEW, BigDecimal.TEN, 0, null));

        orders.update(read);                                  // version 0 becomes 1
        var error = assertThrows(HttpStatusException.class, () -> orders.update(read));
        assertEquals(409, error.status());
    }
}
```

## Coming from Spring Boot or NestJS

| Spring Data JPA | TypeORM or Prisma | Black Marlin |
| --- | --- | --- |
| `interface Orders extends JpaRepository<Order, UUID>` | `dataSource.getRepository(Order)`, or `prisma.order` | `@Repository interface Orders extends CrudRepository<Order, UUID>` |
| `save(order)`, which inserts or merges | `save(order)` | `insert(order)` or `update(order)`; `upsert` when you mean either |
| `saveAll(orders)` | `save([...])`, or `createMany` | `insertAll(orders)`, as multi-row inserts |
| `findById(id)` | `findOneBy({ id })`, which returns `null` | `findById(id)` returns `Optional`; `getById(id)` answers 404 |
| Cascades and `orphanRemoval` | `cascade: true` | Nothing cascades: write each table |
| `OptimisticLockException` | `OptimisticLockVersionMismatchError` | A 409 naming the entity |
| `DataIntegrityViolationException` | `QueryFailedError` | A 409 naming the constraint, or the field of a `@Unique` |

The implementation is a class the build writes, not a proxy made at startup: open it in
`build/generated`, or see each method's SQL in the Dev UI.

## When it fails

**The repository isn't in the module's providers**:

```text
BookmarksService.java:15: error: BookmarksService needs BookmarksRepository, but
  BookmarksModule doesn't provide it and none of its imports export it. Add
  BookmarksRepository to providers, or import a module that exports it.
```

**A row that isn't there**, from `getById` or `update`, answers 404. **A stale version, a missing
row a foreign key points at, or a duplicate id** answers 409. The problem's `detail` says which:

```text
404  No Order with id 0c4c4f53-dbad-48a2-8a37-45f2f9f872e6.
409  Order 01a2b3f3-c46f-7be5-bf4a-5f03bf2e5621 was changed by someone else after you read
  it (you had version 0). Load it again and reapply your change.
409  This order refers to a row that doesn't exist, or other rows still refer to it
  (orders_customer_id_fkey).
409  Another customer already has this ID or another unique value (customers_pkey).
```

**The database is down, or no connection was free** within 5 seconds: the request answers 503
with `Retry-After: 5`, and the log has the reason, such as `No database connection free after
5000 ms. Raise db.pool-size or shorten transactions.` In code, it's a `DataException` whose
`unavailable()` is true. Catch `DatabaseException` to handle every store the app has; see
[What Marlin's exceptions answer](../overview/errors.md#what-marlins-exceptions-answer).

## Related pages

- [Entities](entities.md): the record a repository reads and writes
- [Queries](queries.md): methods by name, `@Query`, typed queries and keyset pages
- [Raw SQL with Db](sql.md): what repositories don't cover
- [Interceptors and transactions](../overview/interceptors.md#transactions): `@Transactional`
