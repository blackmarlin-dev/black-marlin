---
title: Builders & withers for records
---

# Builders & withers for records

Records give you a constructor, accessors, `equals`, `hashCode` and `toString`. Two annotations add
what records leave out, without Lombok:

- `@Builder` writes a builder, so a call names each value it sets.
- `@With` writes **withers**: `order.withStatus(PAID)` returns a copy with one component changed.
  Records are immutable, so they have no setters; withers take their place.

Both are generated at build time as plain Java files next to your record. Nothing is reflective,
and there's no runtime cost: `build()` and every wither call the record's canonical constructor,
as code you'd write by hand.

## Adding them

```bash
marlin g builder Order          # adds @Builder
marlin g with Order             # adds @With and `implements OrderWith`
marlin g builder Order --with   # both
marlin remove builder Order     # takes @Builder away again (likewise `remove with`)
```

Or write them yourself:

```java
@Builder @With
public record Order(UUID id, @NotNull String customer, Status status, List<Line> lines)
        implements OrderWith {
}
```

Use either annotation alone or both together:

| Annotation | You get | The record needs |
| --- | --- | --- |
| `@Builder` | `OrderBuilder` | nothing more |
| `@With` | `withId(...)`, `withCustomer(...)` and the rest, from `OrderWith` | `implements OrderWith` |
| both | the above, plus `order.toBuilder()` | `implements OrderWith` |

`@With` needs the `implements` clause because a build step can't add methods to your record: the
withers live in the generated interface `OrderWith`, and the record picks them up by implementing
it. If the clause is missing, the build fails with the exact line to add.

## Builders

```java
Order order = OrderBuilder.builder()
    .customer("Ada")
    .lines(List.of(tea))
    .build();

// Start from an existing record and change a few components.
Order shipped = OrderBuilder.from(order).status(Status.SHIPPED).build();
```

- A component you don't set is `null`, `0` or `false`, as with `new`. Lists, sets and maps you don't
  set are empty instead of null.
- A `@NotNull` component left unset fails `build()` with
  `Order.customer is @NotNull: call customer(...) before build().`

## Withers

```java
Order paid = order.withStatus(Status.PAID);    // a new Order; `order` is unchanged
Order more = paid.toBuilder().lines(moreLines).build();
```

## Defaults and checks live in the record

Because builders and withers call the canonical constructor, the record's compact constructor
runs for them too. Keep defaults and checks there, in one place for every way a record is made:

```java
@Builder
public record Order(UUID id, String customer, Status status) {
    public Order {
        if (status == null) {
            status = Status.NEW;
        }
        Objects.requireNonNull(customer, "customer");
    }
}
```

`@Default` is for `@Config` records, where the default is config text. On a `@Builder` record that
isn't a config record, the build points you to the compact constructor instead.

## Names, generics and nesting

- The generated types sit in the record's package, and are public only when the record is.
- Type parameters carry over: `record Page<T>(List<T> items, int total)` gets `PageBuilder<T>`
  (`PageBuilder.<String>builder()`) and `PageWith<T>`.
- A record nested in a class gets the class's name in front: `Shop.Order` gets `ShopOrderBuilder`
  and `ShopOrderWith`.
- A private record, or one inside a private class, fails the build, since the generated classes
  couldn't reach it. Records declared inside a method aren't seen by the build at all, so give
  them their own file or put them in a class.

## Coming from Lombok

| Lombok | Black Marlin |
| --- | --- |
| `@Builder` on a class or record | `@Builder` on a record; the builder is `OrderBuilder.builder()` |
| `@With` | `@With`, plus `implements OrderWith` on the record |
| `@Builder(toBuilder = true)` | `order.toBuilder()`, when the record has both |
| `@Builder.Default` | The record's compact constructor |
| `@Singular` adders | Not generated: set the whole list |

Lombok changes your class inside the compiler. Marlin writes ordinary source files you can open,
read and step into, so it needs no IDE plugin.

## When it fails

| Mistake | Error |
| --- | --- |
| `@With` without the `implements` clause | ``Order has @With, so it implements OrderWith, the generated interface its withers come from: record Order(...) implements OrderWith { }. Or run `marlin g with Order`.`` |
| `@Default` on a builder record | `@Default on Order.quantity is config text, for @Config records. Make it Integer, so an unset value is null, and set the default in its compact constructor: public Order { if (quantity == null) quantity = ...; }` |
| A private record | ``Order is private, so the classes @Builder generates can't reach it. Make it package-private (drop `private`).`` |
| A `@NotNull` component left unset | `Order.customer is @NotNull: call customer(...) before build().`, thrown by `build()` |

## Related pages

- [Validation and binding](../overview/validation-and-binding.md): constraints such as `@NotNull`
- [Compile-time wiring](compile-time-wiring.md): the other files the processor writes
- [Configuration](../overview/configuration.md): `@Config` records and `@Default`
- ADR 0067 in the repository: the decision, and what was left out (setters, Lombok, collection
  adders)
