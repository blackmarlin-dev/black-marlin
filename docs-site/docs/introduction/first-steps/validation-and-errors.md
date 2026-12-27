---
title: 3. Validation and errors
---

# 3. Validation and errors

In this part you decide what a valid bookmark is, keep each link on the shelf once, and see the
errors a client gets.

## Rules on the request

Constraints go on the request record's components. Marlin checks them before the controller runs
and answers 400 listing every field that fails, so the controller only ever sees valid input:

```java title="src/main/java/com/example/shelf/bookmarks/dto/CreateBookmarkRequest.java"
package com.example.shelf.bookmarks.dto;

import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Pattern;
import dev.blackmarlin.validation.Size;

/** Checked before the controller runs; a bad request gets a 400 listing every invalid field. */
public record CreateBookmarkRequest(
    @NotBlank
    @Size(max = 2000)
    @Pattern(regexp = "https?://\\S+", message = "must start with http:// or https://")
    String url,
    @NotBlank @Size(max = 200) String title,
    @Size(max = 2000) String note) {
}
```

Put the same rules on `UpdateBookmarkRequest`. A bad request now gets every problem at once:

```bash
curl -X POST localhost:6275/bookmarks -H 'Content-Type: application/json' \
  -d '{"url":"openjdk.org","title":"","note":"x"}'
```

```json
{"type":"about:blank","title":"Bad Request","status":400,
 "detail":"2 fields are invalid: url, title",
 "errors":[{"field":"url","message":"must start with http:// or https://"},
           {"field":"title","message":"must not be blank"}]}
```

A form can show each `message` next to its `field`. The checks are written into the generated
code at build time; nothing reads annotations while the app runs.

| Constraint | Checks |
| --- | --- |
| `@NotNull`, `@NotBlank`, `@NotEmpty` | present; not empty or only spaces; not an empty text or list |
| `@Size(min, max)` | length of a text, or number of items |
| `@Min`, `@Max`, `@Positive`, `@PositiveOrZero` | numbers |
| `@Email` | an email address |
| `@Pattern(regexp)` | the whole value matches |

Each takes `message` to replace the default. [Validation and binding](../../overview/validation-and-binding.md)
covers nested records, lists, route parameters and your own constraints.

## Each link once

Saving the same link twice is a mistake, so make `url` unique. Declare it on the entity, where the
queries that rely on it live:

```java title="src/main/java/com/example/shelf/bookmarks/entity/Bookmark.java"
package com.example.shelf.bookmarks.entity;

import dev.blackmarlin.data.CreatedAt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import dev.blackmarlin.data.Unique;
import dev.blackmarlin.data.UpdatedAt;
import dev.blackmarlin.data.Version;
import java.time.Instant;
import java.util.UUID;

/**
 * A saved link. Components map to snake_case columns; the database sets the id (a UUIDv7 when
 * null), the timestamps and the version.
 */
@Table("bookmarks")
public record Bookmark(
    @Id UUID id,
    @Unique String url,
    String title,
    String note,
    @Version long version,
    @CreatedAt Instant createdAt,
    @UpdatedAt Instant updatedAt) {

    public static Bookmark of(String url, String title, String note) {
        return new Bookmark(null, url, title, note, 0, null, null);
    }

    public Bookmark withDetails(String url, String title, String note) {
        return new Bookmark(id, url, title, note, version, createdAt, updatedAt);
    }
}
```

A declaration needs a matching index in the database, and the build can check that. Have Marlin
snapshot the schema the migrations create:

```bash
marlin db sync
```

```text
Wrote db/schema.json: 1 table from 1 migration (postgres:17-alpine).
build.gradle.kts now passes it to the processor, so the build checks @Table records and
@Query SQL against it.
Commit db/schema.json. Run marlin db sync again after changing a migration or a @Query.
```

It applies the migrations to a throwaway Postgres in Docker and writes what it finds to
`db/schema.json`. From now on, every build compares the entities and queries with that file. The
`@Unique` you just added has no index yet, so the build stops:

```text
Bookmark.java:19: error: bookmarks needs the unique index (url) for @Unique on
Bookmark.url. Run
`marlin g migration` to draft it, or remove the @Unique.
```

The same check catches a misspelled column, a type that doesn't fit, or SQL in a `@Query` that
Postgres would reject, before the app runs. Draft the migration:

```bash
marlin g mig unique-bookmark-urls
```

```sql title="src/main/resources/db/migration/V2__unique_bookmark_urls.sql"
-- unique_bookmark_urls
-- Drafted by `marlin g migration` from the difference between the @Table records and db/schema.json.
-- Review every statement: Flyway applies it once each, at startup, and nothing here is undone.
-- It drafts the foreign keys result shapes follow and the indexes @Index and @Unique declare, but
-- no other keys, indexes or constraints, and it never drops a column or a table: add what you need.
-- @Unique on Bookmark.url. On a large table, use `create index concurrently` in a migration of its own.
create unique index bookmarks_url_key on bookmarks (url);
```

Read the draft before you keep it: it's SQL that will run on your database. This one is right as
it is. Update the snapshot, and the build passes:

```bash
marlin db sync
marlin test
```

`V1` already ran on your development database, so the change is a new migration, `V2`, as part 2
said. `marlin dev` applies it on the next restart.

## The 409

```bash
curl -X POST localhost:6275/bookmarks -H 'Content-Type: application/json' \
  -d '{"url":"https://openjdk.org/jeps/0","title":"JEP index again"}'
```

```json
{"type":"about:blank","title":"Conflict","status":409,
 "detail":"Another bookmark already has this URL.",
 "errors":[{"field":"url","message":"is already taken"}]}
```

You didn't write a check for it. The insert hits the unique index, and because the entity declares
it, Marlin answers 409 naming the field, in the same `errors` list a validation failure uses.
Checking first in the service would leave a gap: two requests at the same moment could both pass
the check. The index can't be raced.

## Errors you throw

The generator wrote `BookmarkNotFoundException`:

```java title="src/main/java/com/example/shelf/bookmarks/exception/BookmarkNotFoundException.java"
package com.example.shelf.bookmarks.exception;

import dev.blackmarlin.core.http.HttpStatusException;
import java.util.UUID;

public class BookmarkNotFoundException extends HttpStatusException {

    private static final long serialVersionUID = 1L;

    public BookmarkNotFoundException(UUID id) {
        super(404, "Bookmark " + id + " not found");
    }
}
```

Throw an `HttpStatusException` anywhere a request runs and the client gets its status and message
as a problem, like the 404 in part 2. For your own exception classes, `@ErrorStatus(409)` gives
them a status, and an `ErrorMapper` shapes the answer; see [Errors](../../overview/errors.md). In
production, unexpected exceptions answer 500 without their details, which go to the log.

## Test it

```java title="src/test/java/com/example/shelf/bookmarks/controller/BookmarksControllerTest.java"
package com.example.shelf.bookmarks.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.shelf.AppModule;
import com.example.shelf.bookmarks.entity.Bookmark;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** One app serves every test in this class; each test makes its own bookmarks. */
@MarlinTest(AppModule.class)
class BookmarksControllerTest {

    @Test
    void createsReadsUpdatesAndDeletes(TestClient client) {
        var created = client.post("/bookmarks", Map.of("url", "https://openjdk.org", "title", "OpenJDK"));
        assertEquals(201, created.status());
        Bookmark row = created.json(Bookmark.class);

        assertEquals("OpenJDK", client.get("/bookmarks/" + row.id()).json(Bookmark.class).title());
        var renamed = Map.of("url", "https://openjdk.org", "title", "The OpenJDK project");
        assertEquals(200, client.put("/bookmarks/" + row.id(), renamed).status());
        assertEquals(204, client.delete("/bookmarks/" + row.id()).status());
        assertEquals(404, client.get("/bookmarks/" + row.id()).status());
    }

    @Test
    void rejectsAMissingTitle(TestClient client) {
        var response = client.post("/bookmarks", Map.of("url", "https://openjdk.org"));
        assertEquals(400, response.status());
        assertTrue(response.body().contains("\"field\":\"title\""), response.body());
    }

    @Test
    void rejectsAnAddressThatIsntOnTheWeb(TestClient client) {
        var response = client.post("/bookmarks", Map.of("url", "openjdk.org", "title", "OpenJDK"));
        assertEquals(400, response.status());
        assertTrue(response.body().contains("must start with http:// or https://"), response.body());
    }

    @Test
    void refusesTheSameAddressTwice(TestClient client) {
        var first = Map.of("url", "https://dev.java/learn", "title", "Learn Java");
        assertEquals(201, client.post("/bookmarks", first).status());
        var again = client.post("/bookmarks", first);
        assertEquals(409, again.status());
        assertTrue(again.body().contains("\"field\":\"url\""), again.body());
    }
}
```

```bash
marlin test
git add -A && git commit -m "Validate bookmarks; each link once"
```

Commit `db/schema.json` with the migration. Your teammates' builds and CI then check against the
same schema, without Docker.

:::tip Coming from NestJS
| NestJS | Black Marlin |
| --- | --- |
| class-validator: `@IsNotEmpty()`, `@MaxLength(200)`, `@Matches(/…/)` | `@NotBlank`, `@Size(max = 200)`, `@Pattern(regexp = "…")` |
| `ValidationPipe` | Always on for `@Body` records |
| `throw new NotFoundException()` | `throw new HttpStatusException(404, "...")`, or a subclass |
| Exception filters | `ErrorMapper` |
:::

:::tip Coming from Spring Boot
| Spring Boot | Black Marlin |
| --- | --- |
| Bean Validation with `@Valid` | Constraints on the record; no `@Valid` needed |
| `ResponseStatusException` | `HttpStatusException` |
| `@ControllerAdvice` with `@ExceptionHandler` | `ErrorMapper`, or `@ErrorStatus` on the exception |
| `spring.jpa.hibernate.ddl-auto=validate` | `marlin db sync` and checks at build time |
:::

**Next:** [4. Authentication and authorization](authentication-and-authorization.md).
