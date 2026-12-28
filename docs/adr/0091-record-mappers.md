# 0091. Record mappers generated at build time

**Status:** Proposed, before launch · **Date:** 2026-12-29 · **Builds on:** [0009](0009-transactional-through-generated-subclasses.md), [0067](0067-builders-and-withers-for-records.md), [0070](0070-records-from-a-field-list.md), [0083](0083-money-and-currency.md)

## Context
Apps copy between records all day: an entity to the DTO a route returns, a request to an
entity, a patch onto an existing row. Written by hand, it's long, and a new field is easy to
forget in one direction.

- **ModelMapper** matches fields by reflection at run time. It's slow, guesses when names are
  close, and reports mistakes in production. Marlin's wiring doesn't use reflection.
- **MapStruct** generates plain Java at build time from an interface. It's as fast as hand-written
  code, but by default an unmapped target field is only a warning.

Marlin's processor already writes readable Java, so mappers fit it the way repositories do.

## Decision

### MP1. A mapper is an interface
```java
@Mapper
public interface OrderMapper {

    OrderDto toDto(Order order);

    List<OrderDto> toDtos(List<Order> orders);

    @Map(target = "customerName", from = "customer.name")
    @Map(target = "status", constant = "OPEN")
    Order toEntity(NewOrder request, UUID id, Instant createdAt);

    Order update(Order existing, OrderPatch patch);
}
```
- The processor writes `OrderMapper_Impl`: `new OrderDto(order.id(), order.total(), ...)`, a
  constructor call per method, readable like the rest of the wiring. Modules list mappers in
  `providers`, and any provider injects them.
- Components match by name. `@Map` takes a path (`customer.name`), a constant, or a method of
  the mapper for one component (`using = "formatPhone"`).
- Extra parameters fill components by name, such as `id` and `createdAt` above.

### MP2. Strict
- Every component of the target record must be filled: from the source, an extra parameter, an
  `@Map`, or an `@Default` on the target. Otherwise the build fails and names the component and
  the ways to fill it.
- A source component nothing reads is fine, since DTOs are usually smaller than entities.
  `@Mapper(unread = ERROR)` makes it an error, for mappers that must carry everything.
- A type that doesn't convert fails the build and names both types.

### MP3. Conversions
- Same types, boxing and unboxing, and widening numbers.
- Enums by constant name, both ways, and enum to and from `String`. A constant missing on the
  other side fails the build.
- Nested records, lists, sets and maps, through the mapper's other methods, or a mapper in
  `@Mapper(uses = AddressMapper.class)`.
- `Optional<T>` to and from a nullable `T`.
- `Money` (ADR 0083) only to `Money`, never to a bare number.

### MP4. Updates
`Order update(Order existing, OrderPatch patch)` copies the patch's non-null components, and for
`Optional` components only the present ones, onto `existing` through its withers (ADR 0067). It
returns a new record, since records don't change. `@Map(target = "...", ignore = true)` keeps a
component, such as `id` or `createdAt`, from ever being patched.

### MP5. The CLI
`marlin g mapper order --from Order --to OrderDto` writes the interface with both directions and
a test. `marlin g dto --from Order` (ADR 0070) can add the mapper too.

## Not doing
- Mapping by reflection, or at run time from config.
- Mutable classes with setters. Targets are records; for a class, write the code.
- Deep cloning of object graphs, and cycles between records.

## Consequences
- Mapping code is generated and checked, so a new field on a target record fails the build until
  it's mapped. That's the bug the hand-written version hides.
- The processor gains a feature of the size of the builders (ADR 0067), with a failing-build
  test for each check.
- Mappers don't touch `marlin-metadata.json`, since they aren't part of an app's API.
