# 0067. Builders and withers for records, generated at build time

**Status:** accepted · **Date:** 2026-12-25 · **Builds on:** [0002](0002-readable-compile-time-wiring.md), [0005](0005-java-25-final-features-only.md)

## Context
Marlin apps model data as records: request bodies, entities, events, config. Records already have
a constructor, accessors, `equals`, `hashCode` and `toString`. What developers coming from Lombok
miss is:
- **builders** for records with many components, so a call names what it sets;
- **withers**, a copy with one component changed (`order.withStatus(PAID)`). Records are
  immutable, so they have no setters; a wither is the record's version of a setter.

Lombok adds these by rewriting the class being compiled through javac's internal APIs. That costs
nothing at runtime, but it breaks with new JDK releases until Lombok catches up, needs an IDE
plugin, and runs code that isn't in any source file. That goes against ADR 0002 (generated code is
readable source) and ADR 0005 (final, supported features only). Java's own answer, derived record
creation (`order with { status = PAID; }`, JEP 468), is still a preview feature.

The supported route is the one RecordBuilder and Immutables take: an annotation processor may not
change a class, but it may write new ones next to it. `@Builder` has been reserved in
marlin-annotations for this.

## Decision

### Two annotations, used apart or together
```java
@Builder @With
public record Order(UUID id, String customer, Status status, List<Line> lines) implements OrderWith {}
```

| Annotation | Generates | The record must |
| --- | --- | --- |
| `@Builder` | `OrderBuilder`: `OrderBuilder.builder()`, a setter-style method per component, `build()`, and `OrderBuilder.from(order)` | nothing more |
| `@With` | `OrderWith`, an interface with `withStatus(...)` and the other withers as default methods | declare `implements OrderWith` |

- **`implements OrderWith` is required for `@With`** because a processor can't add methods to the
  record; the record picks them up from the generated interface. A record with `@With` and without
  the clause fails the build with the line to add. With both annotations, `OrderWith` also has
  `toBuilder()`.
- **Plain code, no runtime cost:** `build()` and every wither call the canonical constructor, as
  hand-written code would. Nothing is reflective; marlin-annotations stays a compile-time
  dependency, and the generated classes use only the JDK.
- **The record keeps its own rules:** a compact constructor that validates or fills a default
  runs for builders and withers too, so there's one place for both. `build()` also refuses a
  missing `@NotNull` component (dev.blackmarlin.validation), naming the component and the call
  that sets it.
- **Unset components** are `null`, `0` or `false`, as with `new`. Lists, sets and maps left unset
  are empty rather than null.
- **Generics** carry over: `record Page<T>(List<T> items, int total)` gets `PageBuilder<T>` and
  `PageWith<T>`.
- **Names and visibility follow the record:** the generated types sit in its package, are public
  only when it is, and a record nested in `Shop` gets `ShopOrderBuilder` and `ShopOrderWith`.

### Build errors, each naming the fix
- `@Builder` or `@With` on a class, enum or interface: they're for records.
- On a private record, or one inside a private class: the generated classes can't reach it.
  (Records declared inside a method aren't visible to annotation processors at all; the docs say
  so.)
- `@With` without `implements OrderWith`.
- `@Default` on a component of a `@Builder` record that isn't a `@Config` record. `@Default` is
  config text; a builder's default belongs in the compact constructor
  (`if (status == null) status = Status.NEW;`).

### The CLI adds them
`marlin g builder Order` adds `@Builder`, its import, and nothing else. `marlin g with Order` adds
`@With`, its import, and `implements OrderWith`, keeping any interfaces already listed.
`marlin g builder Order --with` does both. `marlin remove builder|with Order` takes them away
again. The record is found by name in the project's sources. It's edited only if the git tree
is clean or `--force` is given, like other `marlin g` commands.

## Not doing
- **Lombok, or anything that rewrites the record.**
- **Setters on records.** Withers return a new record.
- **`@Getter`, `@Setter`, `@Data` or `@Value` for classes.** Records cover `@Value`, and an IDE
  writes accessors for the few mutable classes left.
- **Adders for collections** (`addLine(...)`, Lombok's `@Singular`) for now; the builder takes
  the whole list.
- **Moving to derived record creation** while it's a preview. When it's final, withers can
  point to it in their docs, and both can coexist.

## Consequences
- Builders and withers stay in step with the record on every build, since they're generated from
  its components.
- The generated files are ordinary Java a developer can open, step through and read in review.
- One `implements` clause per `@With` record is the price of staying on supported Java;
  `marlin g with` writes it.
