---
title: Related rows
---

# Related rows

To load an order with its customer and items, declare the result as a record that starts with
the entity, followed by what's related to it:

```java
public record OrderDetails(Order order, Customer customer, List<OrderItem> items) {
}

@Repository
public interface Orders extends CrudRepository<Order, UUID> {

    Optional<OrderDetails> findDetailsById(UUID id);

    Page<OrderDetails> findDetailsByStatus(Status status, PageRequest page);

    List<OrderDetails> details(List<Order> orders);   // for rows from select()
}
```

After the entity, each component is one of these:

| Component | What it holds |
| --- | --- |
| `Customer customer` | one related row, or `null` when the key is null |
| `List<OrderItem> items` | the related rows, ordered by id; empty when there are none |
| `CustomerCard customer` or `List<ItemLine> items` | a record built the same way around the related entity, for another level |

The orders are read first, then each component with one query, however many orders came back:
`select ... from order_items where order_id = any(?)`. `OrderDetails` above always takes three
queries (four as a `Page`, which also counts), for one order or a thousand. Nothing is loaded later or on access. Every related row is
a `@Table` record, and a tenant-scoped one keeps its tenant filter.

The build finds how tables relate from the foreign keys in `db/schema.json` (see below). For a
single row, the key can be on the entity (`orders.customer_id` references `customers.id`) or on
the related table, as long as that column is unique (`invoices.order_id` with a unique index).
For a `List`, the key is on the related table. The entity holding the key needs a component for
it, such as `UUID customerId`, and both keys need the same type.

When two foreign keys link the same tables, or the build has no `db/schema.json`, name the column
with `@Via`:

```java
public record BookDetails(Book book, @Via("author_id") Author author, @Via("editor_id") Author editor) {
}
```

```text
error: BookDetails.author could follow books.author_id or books.editor_id. Say which with
@Via("author_id").
```

Without a snapshot, the build can't tell whether a key on the related table is unique, so a
single-row component checks it when loading. Two rows with the same key fail with a message
naming the column. A `@Unique` on that component of the related record settles it at build time.

## Many-to-many

When a join table holds only the two keys, name it with `@Via(table = ...)`; there's no entity for
it:

```java
public record OrderView(Order order, @Via(table = "order_tags") List<Tag> tags) {
}
```

The build finds the join table's foreign keys to `orders` and `tags` in `db/schema.json`. Without
a snapshot, or when a table links to itself, name the columns:
`@Via(table = "order_tags", from = "order_id", to = "tag_id")`. It's one query for the component,
however many orders: the tags joined to `order_tags` where `order_id = any(?)`, the only join
there is. It reads only: add and remove links with an entity for the join table, or a `@Query`.

A full-SQL `@Query` can return a shape too, when it selects the entity's columns:
`@Query("select * from orders where ...") List<OrderDetails> late()`. A method that takes the
entity, or a list of it, and returns the shape loads it for rows you already have, such as from
`select()` or a keyset `slice`.

There are no joins, so each row comes back once and a query's cost doesn't multiply with the
number of related rows. A record that holds itself, such as `CategoryTree(Category category,
List<CategoryTree> children)`, doesn't build, because it would load without end. Give each level
its own record instead. To read counts or sums, use a `@Query`.
