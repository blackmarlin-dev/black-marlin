---
title: Mappers (MapStruct)
---

# Mappers (MapStruct)

A mapper copies one record into another: an entity into the view a route returns, a request
into an entity, a patch onto a row. You write an interface, and the annotation processor writes
the class when you build, with one constructor call per method. It does what MapStruct does for
Spring apps, without the reflection ModelMapper uses.

- Components match by name, and `@Mapping` covers the rest: a path, a constant, a method, or
  nothing.
- Every component of the target must be filled. A new component on a view fails the build until
  it's mapped, rather than coming out null in production.
- The generated class is plain Java you can read, as fast as writing it by hand.

## Quick start

Say the bookmarks module has an entity, a request and the view its routes return:

```java
@Table("bookmarks")
public record Bookmark(@Id UUID id, String ownerEmail, String url,
        String title, Visibility visibility, Instant savedAt) {
}

public enum Visibility { PRIVATE, PUBLIC }

public record NewBookmark(String url, String title) {
}

public record BookmarkView(UUID id, String url, String title,
        String visibility) {
}
```

`marlin g mapper` writes a mapper for two records that exist, both ways, with a test:

```bash
marlin g mapper bookmark --from Bookmark --to BookmarkView
```

```text
Created src/main/java/com/example/shelf/bookmarks/BookmarkMapper.java
Created src/test/java/com/example/shelf/bookmarks/BookmarkMapperTest.java
Registered BookmarkMapper in
  src/main/java/com/example/shelf/bookmarks/BookmarksModule.java (providers)
Note: components that only one of Bookmark and BookmarkView has are ignored; map
  them with @Mapping(target, from) where they come from elsewhere
```

It marks what the view doesn't have, `ownerEmail` and `savedAt`, with `ignore = true` in the
method back to `Bookmark`, so it builds; fill them or remove that method. Or write the mapper
yourself, as an interface with `@Mapper`:

```java
package com.example.shelf.bookmarks;

import dev.blackmarlin.annotations.Mapper;
import dev.blackmarlin.annotations.Mapping;
import java.time.Instant;
import java.util.List;

@Mapper
public interface BookmarkMapper {

    BookmarkView toView(Bookmark bookmark);

    List<BookmarkView> toViews(List<Bookmark> bookmarks);

    @Mapping(target = "id", ignore = true)
    @Mapping(target = "visibility", constant = "PRIVATE")
    Bookmark toBookmark(NewBookmark request, String ownerEmail,
            Instant savedAt);
}
```

List it in the module's `providers`, and inject it like any provider:

```java
@Module(providers = {BookmarkMapper.class, Bookmarks.class})
public final class BookmarksModule {
}
```

```java
package com.example.shelf.bookmarks;

import java.time.Instant;

public class Bookmarks {

    private final BookmarksRepository repository;
    private final BookmarkMapper mapper;

    public Bookmarks(BookmarksRepository repository, BookmarkMapper mapper) {
        this.repository = repository;
        this.mapper = mapper;
    }

    public BookmarkView save(String ownerEmail, NewBookmark request) {
        Bookmark saved = repository.save(
            mapper.toBookmark(request, ownerEmail, Instant.now()));
        return mapper.toView(saved);
    }
}
```

The build writes `BookmarkMapper_Impl` in `build/generated`, shown here with package names left
out:

```java
public final class BookmarkMapper_Impl implements BookmarkMapper {

    @Override
    public BookmarkView toView(Bookmark bookmark) {
        if (bookmark == null) {
            return null;
        }
        return new BookmarkView(
            bookmark.id(),
            bookmark.url(),
            bookmark.title(),
            name(bookmark.visibility()));
    }

    @Override
    public Bookmark toBookmark(NewBookmark request, String ownerEmail,
            Instant savedAt) {
        if (request == null) {
            return null;
        }
        return new Bookmark(
            null,
            ownerEmail,
            request.url(),
            request.title(),
            Visibility.PRIVATE,
            savedAt);
    }

    // ... toViews, and name(Enum<?> value) for the enum as text
}
```

A null record in gives null out, and a list is mapped with the single-record method.

## Matching by name

A component of the target is filled, in order, by:

1. a parameter of the same name, such as `ownerEmail` and `savedAt` above;
2. a component of the same name on one of the record parameters, such as `request.url()`;
3. a `@Mapping` for it, which comes before both;
4. a `@Default("...")` on the target's component, when nothing above fills it.

```java
public record BookmarkCard(String url,
        @Default("PRIVATE") Visibility visibility) {
}
```

`@Default` is the one builders read (see
[builders and withers](../fundamentals/builders-and-withers.md)), and takes the values
`constant` takes.

If two record parameters both have the component, the build asks you to choose with
`@Mapping(target = "title", from = "request.title")`.

A component of the source that nothing reads is fine, since views are usually smaller than
entities. For a mapper that must carry everything, such as one that copies a row into an
archive table, `@Mapper(unread = Mapper.Unread.ERROR)` makes it a build error.

## @Mapping

Each `@Mapping` names a `target` component and says how to fill it, in one way:

| `@Mapping` | Fills the component with |
| --- | --- |
| `from = "title"` | Another component, or a parameter |
| `from = "owner.address.city"` | A path through records, null if a step is null |
| `constant = "PRIVATE"` | A value written in the code: text, a number, `true`, or an enum constant |
| `using = "slug"` | What a method of the mapper returns for the component of the same name |
| `from = "title", using = "slug"` | What the method returns for `title` |
| `ignore = true` | Null, zero or false; in an update, the existing value |

`using` names a `default` or `static` method of the mapper that takes one value:

```java
@Mapper
public interface BookmarkMapper {

    @Mapping(target = "slug", from = "title", using = "slug")
    BookmarkCard toCard(Bookmark bookmark);

    default String slug(String title) {
        return title.strip().toLowerCase().replaceAll("[^a-z0-9]+", "-");
    }
}
```

A path that reaches a primitive component, such as `owner.age` with `int age`, is null when a
step is null. Into an `int` target that throws `NullPointerException`; make the target
component `Integer` to keep the null.

## Conversions

The processor converts these by itself:

| From | To |
| --- | --- |
| A type | The same type, a wider number, or the boxed or unboxed type |
| An enum | An enum with the same constant names, or its `name()` as `String` |
| A `String` | An enum, by constant name |
| `Optional<T>` | `T`, null when empty |
| `T` | `Optional<T>` |
| A record | Another record, through a method of the mapper, or of a mapper in `uses` |
| A `List` or `Set` | A `List` or `Set`, each element converted as above |
| A `Map` | A `Map`, each key and value converted as above |

Anything else fails the build and names both types, so you can add a `using` method. An enum
constant without a match on the other side fails the build too, rather than throwing at run
time. `Money` (see [Money](money.md)) maps only to `Money`, never to a bare number.

A record inside a record maps through another method of the same mapper:

```java
@Mapper
public interface OrderMapper {

    OrderView toView(Order order);

    AddressView toView(Address address);
}
```

`toView(Order)` calls `toView(Address)` for the order's address, and a method that returns
`List<OrderView>` calls `toView(Order)` for each one.

A method another mapper has already is found through `uses`, rather than written twice:

```java
@Mapper(uses = AddressMapper.class)
public interface OrderMapper {

    OrderView toView(Order order);
}
```

The generated class keeps its own `AddressMapper_Impl`. Mappers that use each other in a
cycle fail the build, since each would build the other forever.

## Updates

A method that takes an existing record and a patch, and returns the existing record's type, is
an update. The patch's components that aren't null replace the existing ones, and the rest stay:

```java
public record BookmarkPatch(String title, Visibility visibility) {
}
```

```java
@Mapper
public interface BookmarkMapper {

    Bookmark update(Bookmark existing, BookmarkPatch patch);
}
```

```java
Bookmark renamed = mapper.update(bookmark,
    new BookmarkPatch("JDK 25 notes", null));
```

An `Optional` component changes the value only when it's present. A primitive component can't
be left out of a patch, so the build asks for `Integer` or `Optional<Integer>` instead. Records
don't change, so `update` returns a new one; pass it to `repository.update(...)`.

`@Mapping(target = "ownerEmail", ignore = true)` keeps a component from being patched even when
the patch has it.

## Testing

The generated class has a public constructor, so a unit test can use it without the app:

```java
package com.example.shelf.bookmarks;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class BookmarkMapperTest {

    private final BookmarkMapper mapper = new BookmarkMapper_Impl();

    @Test
    void aViewShowsTheVisibilityAsText() {
        Bookmark bookmark = new Bookmark(UUID.randomUUID(), "joy@mail.test",
            "https://openjdk.org", "OpenJDK", Visibility.PUBLIC,
            Instant.now());

        assertEquals("PUBLIC", mapper.toView(bookmark).visibility());
    }
}
```

In a `@MarlinTest`, inject `BookmarkMapper` like any provider.

## Coming from Spring Boot or NestJS

| MapStruct, ModelMapper or NestJS | Black Marlin |
| --- | --- |
| MapStruct `@Mapper(componentModel = "spring")` | `@Mapper`, listed in `providers` |
| MapStruct `@Mapping(target, source)` | `@Mapping(target, from)` |
| MapStruct `@Mapping(..., qualifiedByName)` | `@Mapping(..., using)` |
| MapStruct `@Mapping(..., defaultValue)` | `@Default` on the target's component |
| MapStruct `@Mapper(uses = ...)` | `@Mapper(uses = ...)` |
| MapStruct `@MappingTarget` | An update method, `update(existing, patch)` |
| MapStruct `unmappedTargetPolicy = ERROR` | Always on |
| `modelMapper.map(order, OrderDto.class)` | `mapper.toDto(order)`, checked when you build |
| NestJS `plainToInstance(OrderDto, order)` | `mapper.toDto(order)` |

MapStruct's unmapped targets are a warning by default, and ModelMapper's are found at run time.
Marlin stops the build, since a field left out of a view is the bug mappers exist to prevent.
Targets are records, so there are no setters to call and nothing half-built.

## When it fails

A component nothing fills stops the build, such as an `ownerName` added to `BookmarkView`. The
message lists the ways to fill it:

```
BookmarkMapper.toView: nothing fills BookmarkView.ownerName. Add a parameter
  named ownerName, or a component of that name to Bookmark, or @Mapping(target
  = "ownerName", from = "..."), with constant = or ignore = true instead of
  from. Or give the component @Default("...").
```

A type the processor can't convert names both types, here a `long savedAt` in the view:

```
BookmarkMapper.toView: savedAt is Instant, and the record needs long. Convert
  it with a default method in BookmarkMapper and @Mapping(target = "savedAt",
  using = "...").
```

The build also stops for:

- a `@Mapping` whose target isn't a component;
- two `@Mapping`s for the same target, or one that gives two ways;
- a path with a step that doesn't exist;
- a `constant` that isn't a value of the component's type;
- a `using` method that doesn't exist or doesn't take the value;
- an enum constant missing on the other side;
- a `@Mapper` that is a class, or listed in `controllers`;
- a mapper in `uses` that isn't a `@Mapper` interface, or mappers that use each other.

## Related pages

- [Entities](../data/entities.md): the records you map from.
- [Records from a field list](../cli/records-from-fields.md): `marlin g dto` writes the views.
- [Validation and binding](../overview/validation-and-binding.md): the requests you map to
  entities.
- [Money](money.md): amounts with their currency.
