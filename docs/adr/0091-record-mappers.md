# 0091. Record mappers generated at build time

**Status:** Built · **Date:** 2026-12-29 · **Builds on:** [0009](0009-transactional-through-generated-subclasses.md), [0067](0067-builders-and-withers-for-records.md), [0070](0070-records-from-a-field-list.md), [0083](0083-money-and-currency.md)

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

## Phases
1. MP1 to MP4: `@Mapper` interfaces, `@Mapping` paths, constants, methods and `ignore`, the
   strict checks, the conversions without `uses` and maps, and updates.
2. `@Mapper(uses = ...)`, maps, `@Default` on a target component, and `marlin g mapper` (MP5).

## Consequences
- Mapping code is generated and checked, so a new field on a target record fails the build until
  it's mapped. That's the bug the hand-written version hides.
- The processor gains a feature of the size of the builders (ADR 0067), with a failing-build
  test for each check.
- Mappers don't touch `marlin-metadata.json`, since they aren't part of an app's API.

## Phase 1 as built (2026-12-29)

- The annotation is `@Mapping`, not `@Map`, so it doesn't clash with `java.util.Map` in the files
  that use both. It's repeatable. `@Mapper` and `@Mapping` are in marlin-annotations, so there's
  nothing to add.
- `@Mapping` fills a component in one way: `from` (a component, a parameter or a path), `constant`,
  or `ignore = true`. `using` names a `default` or `static` method of the mapper, and goes with
  `from` or alone, for the component of the same name.
- A path is a private static method per path in the generated class (`fromCustomerAddressCity`),
  with a null check per step. A null that reaches a primitive target component throws
  `NullPointerException`; a boxed target keeps the null.
- `ignore = true` gives null, zero or false, and in an update keeps the existing value.
- An update is a method whose first parameter's type is its return type and whose second is a
  record. It calls the target's constructor, not its withers, so it works for records without
  `@With`. A primitive patch component, or one that matches nothing, fails the build.
- Conversions built: assignable types (with boxing and widening), enum to enum through a
  `switch` helper, enum to and from `String`, `Optional<T>` to and from `T`, a record through
  another method of the mapper, and `List` or `Set` elements. `Money` needs nothing of its own,
  since it only assigns to `Money`.
- A null first parameter gives null; an update gives null for a null `existing` and `existing`
  for a null patch.
- A mapper goes in `providers` and is wired as `new OrderMapper_Impl()`; elsewhere the build
  fails.
- Processor checks, each with a failing-build test in `MappersTest`: an interface, no type
  parameters, methods take something and return a record or a `List` or `Set` of them, no generic
  methods; every component filled; an ambiguous component; `@Mapping` targets, duplicates and
  ways; paths; conversions, enum constants and nested methods; constants; `using` methods; patch
  components; `unread = ERROR`; `controllers`.

## Phase 2 as built (2026-12-29)

- `@Mapper(uses = AddressMapper.class)`: a record conversion the mapper has no method for is
  looked up in the mappers it uses, each a `@Mapper` interface. The generated class keeps one
  `new AddressMapper_Impl()` in a field, so wiring stays `new OrderMapper_Impl()`. Mappers that
  use each other, directly or through others, fail the build, since each would build the other
  forever.
- `Map<K, V>` to `Map<K2, V2>` through a helper method that converts each key and value and keeps
  their order (a `LinkedHashMap`).
- `@Default` is the annotation builders and config records already read, not a new one. On a
  target's component it fills the component when nothing else does, with the values `constant`
  takes; a value of the wrong type fails the build naming the `@Default`.
- `marlin g mapper order --from Order --to OrderView` (alias `map`) writes the interface in the
  module of the `--from` record, both ways. A component only one record has is
  `ignore = true` in the method that would need it, with a comment, so the interface builds as
  written. It registers the mapper in the module's `providers` and writes a test that maps
  null; the build already checks the components. The e2e generates one for an entity and its
  request.
- `marlin g dto --from` writing the mapper too (MP5) wasn't built: `marlin g mapper` after
  `marlin g dto` does the same in two steps.
