---
title: Query builder (TypeORM syntax)
sidebar_label: Query builder (TypeORM)
---

# Query builder (TypeORM syntax)

Every repository has `createQueryBuilder`, with TypeORM's method names, strings and order. If
you know TypeORM's `SelectQueryBuilder`, you can write queries the way you already do:

```java
@Injectable
public class OrderSearch {

    private final Orders orders;

    public OrderSearch(Orders orders) {
        this.orders = orders;
    }

    public List<Order> recentPaid(BigDecimal min, int page) {
        return orders.createQueryBuilder("order")
            .where("order.status = :status", Map.of("status", Status.PAID))
            .andWhere("order.total >= :min", Map.of("min", min))
            .orderBy("order.createdAt", "DESC")
            .skip(page * 20)
            .take(20)
            .getMany();
    }
}
```

The strings become the same query a [typed `select()`](queries.md#typed-queries) builds, with
the same SQL, the same tenant and soft-delete filters, and the same entry in the query log. The
typed builder is the one these docs use elsewhere. This one is for teams that would rather keep
TypeORM's syntax.

## How the strings are read

- `order.status` is the alias, then a property of `Order`. The alias is the one you passed to
  `createQueryBuilder`, or one a join gave. Properties use their Java names (`customerEmail`),
  and the query uses their columns (`customer_email`).
- `:status` is a value from the map, or from `setParameter("status", value)`. It's sent as a
  parameter, never written into the SQL. A value compared with a property is sent as that
  property sends it, so a [stored enum](entities.md) goes as its code.
- `:...ids` sends one parameter per item of a collection: `order.id in (:...ids)`.
- Operators, `and`, `or`, `not`, `in`, `like`, `ilike`, `between`, `is null`, `case`, text in
  single quotes, numbers and Postgres functions such as `lower(...)` are left as they are.

A string can't hold `;`, a comment, `?` or `$1`, or a name in double quotes, so a value can't
change the SQL.

The build checks the strings. Each must be a constant: a literal, or a `static final` string.
For a chain written in one expression from `createQueryBuilder`, the build also checks:

- each alias and property exists, and each relation a join names;
- each `:name` has a value, each value is used, and the value has the property's type;
- the terminal can return what the builder picks, such as `getMany()` after a `select` of values;
- the record `getMany(...)` reads into has a component for each value or `...AndSelect`.

A builder held in a variable, as in conditional queries, has its strings checked one call at a
time, and the rest when it runs, with the same messages:

```java
var query = orders.createQueryBuilder("order");
if (status != null) {
    query.andWhere("order.status = :status", Map.of("status", status));
}
return query.getMany();
```

## Conditions

`where` sets the condition, `andWhere` and `orWhere` add to it, and `Brackets` groups
conditions, as in TypeORM:

```java
List<Order> found = orders.createQueryBuilder("order")
    .where("order.total >= :min", Map.of("min", min))
    .andWhere(new Brackets(qb -> qb
        .where("order.status = :status", Map.of("status", Status.NEW))
        .orWhere("lower(order.customerEmail) like :email")))
    .setParameter("email", "ada%")
    .getMany();
```

With several conditions, each is put in brackets, and they join in the order you added them:
`(a) and ((b) or (c))` above. Map values can't be null: write `order.shippedAt is null`
instead.

## Joins

A join's path is the alias and a relation, the same relations a
[typed select joins](queries.md#joins): `book.author`, `book.chapters`.

```java
List<Book> withEngines = books.createQueryBuilder("book")
    .innerJoin("book.chapters", "chapter")
    .where("chapter.title like :title", Map.of("title", "Engine%"))
    .getMany();
```

- `innerJoin` leaves out books without a matching chapter; `leftJoin` keeps them.
- Each book comes back once, however many of its chapters match.
- The joined table's tenant and soft-delete filters are part of the join.
- Joins start from the query's alias. A path from a joined alias, such as `chapter.notes`, is a
  query for [`@Query`](queries.md#query).

### Loading the joined rows

In TypeORM, `leftJoinAndSelect("book.chapters", "chapter")` fills `book.chapters`. A
marlin-data entity is a record without relation fields, so the related rows go into a result
shape the repository declares, named at the end:

```java
public interface Books extends CrudRepository<Book, UUID> {

    record BookWithChapters(Book book, List<Chapter> chapters) {
    }
}

List<Books.BookWithChapters> shelves = books.createQueryBuilder("book")
    .leftJoinAndSelect("book.chapters", "chapter")
    .where("book.title <> :draft", Map.of("draft", "Draft"))
    .orderBy("book.title")
    .getMany(Books.BookWithChapters.class);
```

The conditions and the order pick the books. Each book's chapters are then loaded in one query
for all of them, as [`books.details(rows)`](relations.md) loads a shape. This differs from
TypeORM: a condition on `chapter` picks which books come back, but each book still gets all of
its chapters, not only the ones that matched.

## Selected values and groups

`select` and `addSelect` read values instead of whole rows. `getRawMany()` returns them as maps,
with TypeORM's keys: `order_status` for `order.status`, or the name you give:

```java
List<Map<String, Object>> totals = orders.createQueryBuilder("order")
    .select("order.status")
    .addSelect("SUM(order.total)", "total")
    .groupBy("order.status")
    .orderBy("total", "DESC")
    .getRawMany();
// [{order_status=PAID, total=50.00}, {order_status=SHIPPED, total=40.00}, ...]
```

A property's value is read as its component's type, such as `Status.PAID` above. An expression's
value is read as JDBC gives it. `getRawOne()` returns the first row as an `Optional`.

For a typed result, declare a record in the repository and pass it to `getMany`. Each
component takes the value of the same name: the name you gave, or the property's own:

```java
public interface Orders extends CrudRepository<Order, UUID> {

    record StatusCount(Status status, long orders) {
    }
}

List<Orders.StatusCount> busy = orders.createQueryBuilder("order")
    .select("order.status")
    .addSelect("COUNT(order.id)", "orders")
    .groupBy("order.status")
    .having("COUNT(order.id) > :one", Map.of("one", 1))
    .getMany(Orders.StatusCount.class);
```

Without a `select`, `getMany(Record.class)` reads the entity's columns of the components'
names, as [`select(Record.class)`](queries.md#projections-and-aggregates) does.

- `orderBy` and `groupBy` can name a selected value, as `orderBy("total", "DESC")` does.
- An expression needs a name: `addSelect("SUM(order.total)", "total")`.
- In a grouped select, each property you select is in `groupBy` or inside an aggregate.
- `distinct()` leaves out repeated rows of the selected values.
- Rows are ordered by your `orderBy`, then by the groups, the distinct values or the id, so pages
  never overlap.

## Pages, counts and soft deletes

| Method | Returns |
| --- | --- |
| `getMany()` | `List<Order>` |
| `getOne()` | `Optional<Order>`: the first row, since Java has no `Order \| null` |
| `getOneOrFail()` | the first row, or a 404 |
| `getManyAndCount()` | `ManyAndCount<Order>`: `items()` as `skip` and `take` pick them, and `count()` of every match |
| `getCount()`, `getExists()` | `long`, `boolean` |
| `getRawMany()`, `getRawOne()` | `List<Map<String, Object>>`, `Optional<Map<String, Object>>` |
| `getSql()`, `getQueryAndParameters()` | the SQL with `?`s; and a `Query` with the values too |

`skip` and `take` are `offset` and `limit`. Since each root row comes back once, they page
by entity, as TypeORM's do. An entity with [`@DeletedAt`](entities.md) skips deleted rows unless
you call `withDeleted()`.

## Row locks

`setLock` takes TypeORM's names. Run it in a transaction, as
[row locks](locks-and-updates.md#row-locks) explain:

| `setLock(...)` | SQL |
| --- | --- |
| `"pessimistic_write"` | `for update` |
| `"pessimistic_read"` | `for share` |
| `"for_no_key_update"` | `for no key update` |
| `"for_key_share"` | `for key share` |

Then `setOnLocked("skip_locked")` leaves out rows others hold, and `setOnLocked("nowait")`
fails at once. `"optimistic"` isn't a lock here: a `@Version` component already makes
`update(entity)` answer 409 when the row changed.

## Updates and deletes

```java
long shipped = orders.createQueryBuilder("order")
    .update(Order.class)
    .set(Map.of("status", Status.SHIPPED))
    .where("status = :paid", Map.of("paid", Status.PAID))
    .execute();
```

As in TypeORM's updates, names can go without the alias here: `status`, or `order.status`.
`execute()` returns how many rows changed, which is TypeORM's `affected`. `@Version`,
`@UpdatedAt` and `@UpdatedBy` move on, as with the repository's
[`update()`](locks-and-updates.md#updates-by-condition).

| Method | Does |
| --- | --- |
| `update().set(Map.of(...))` | changes the matching rows |
| `delete()` | removes them; with `@DeletedAt`, also rows already marked deleted |
| `softDelete()` | marks them deleted |
| `restore()` | clears `deletedAt` on the matching deleted rows |

Each one needs a `where`. To change every row, use the repository's `update()...all()`.

## Coming from Spring Boot or NestJS

| TypeORM | Black Marlin |
| --- | --- |
| `repository.createQueryBuilder("user")` | The same, on every repository |
| `{ name }` | `Map.of("name", name)` |
| `new Brackets(qb => ...)` | `new Brackets(qb -> ...)` |
| `leftJoinAndSelect` filling `user.photos` | `leftJoinAndSelect`, then `getMany(UserWithPhotos.class)` |
| `getOne()` returning `User \| null` | `getOne()` returning `Optional<User>` |
| `getManyAndCount()` returning `[users, count]` | `ManyAndCount<User>`, with `items()` and `count()` |
| `.execute()` returning `{ affected }` | `.execute()` returning the count |
| `"user." + field` | Refused: sort by a request's field with the typed `orderBy(Sort)` |

From Spring Data, the typed [`select()`](queries.md#typed-queries) is the closer fit.

## When it fails

These fail the build:

**A misspelt property**:

```text
OrderSearch.java:9: error: where("order.stauts = :s"): order.stauts isn't a
  property of Order. Did you mean order.status?
```

**A parameter without a value**:

```text
OrderSearch.java:10: error: where("order.status = :status") uses :status, but
  it has no value. Pass Map.of("status", ...) or setParameter("status", ...).
```

**A string built at runtime**:

```text
OrderSearch.java:11: error: orderBy() takes a constant string, so the build
  can check it and no value can change the SQL. To sort by a request's field,
  use the typed select().orderBy(Sort).
```

**A value of the wrong type**:

```text
OrderSearch.java:12: error: where("order.id = :id") gives :id a String, but
  order.id holds UUID. Pass a UUID.
```

**Joined rows with nowhere to go**:

```text
OrderSearch.java:13: error: leftJoinAndSelect loads book.chapters, but
  getMany() returns Book, which has nowhere to put them. Name a record:
  getMany(BookWithChapters.class), with a component named chapters; or use
  leftJoin to filter without loading.
```

**A selected property that isn't grouped**:

```text
OrderSearch.java:14: error: addSelect("order.reference") reads
  order.reference, which isn't grouped or aggregated. Add
  addGroupBy("order.reference"), or aggregate it, as in MAX(order.reference).
```

**An update without a condition**:

```text
OrderSearch.java:16: error: update() without where(...) would change every
  Order. Add a condition; to change every row, use the repository's
  update()...all().
```

What the build can't see, such as a parameter set in another method, fails with the same
message when the query runs, as do builds without the check (an IDE's own compiler, for one):

```text
IllegalArgumentException: where("order.reference = 'A'; drop table orders")
  can't hold ; or a comment: it's one expression, with values in parameters.
```

## Related pages

- [Queries](queries.md): the typed `select()` this builder reads into
- [Relations](relations.md): result shapes, which `...AndSelect` loads into
- [Row locks and bulk updates](locks-and-updates.md): locks and updates in the typed builder
- [Coming from NestJS](../introduction/coming-from-nestjs.md)
