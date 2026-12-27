---
title: 2. Bookmarks in Postgres
---

# 2. Bookmarks in Postgres

In this part you add Postgres, generate a resource with five routes, and shape it into bookmarks.

## Add Postgres

```bash
marlin add postgres
```

```text
Updated build.gradle.kts
Updated src/main/resources/application.yml
Updated .env.example
```

It adds `marlin-data` (entities and repositories), `marlin-flyway` (migrations), the Postgres
driver, and `marlin-testcontainers`, which gives each test run its own Postgres in Docker. The
connection settings go into `application.yml`, read from the environment with defaults for your
machine:

```yaml
db:
  url: ${DB_URL:jdbc:postgresql://localhost:5432/shelf}
  user: ${DB_USER:postgres}
  password: ${DB_PASSWORD:postgres}
  pool-size: 10
```

For a Postgres to develop against, let Marlin write a Compose file:

```bash
marlin add docker
docker compose up -d postgres
```

`compose.yaml` holds the app and every service it uses; `marlin add docker` rewrites it after each
`marlin add`. The Postgres it starts matches the defaults above, so `.env` needs nothing yet. If
port 5432 is taken on your machine, set `POSTGRES_PORT=55432` and
`DB_URL=jdbc:postgresql://localhost:55432/shelf` in `.env`.

```bash
git add -A && git commit -m "Add Postgres"
```

## Generate the resource

```bash
marlin g res bookmarks
```

```text
Created src/main/java/com/example/shelf/database/DatabaseModule.java
Created src/main/java/com/example/shelf/bookmarks/BookmarksModule.java
Created src/main/java/com/example/shelf/bookmarks/entity/Bookmark.java
Created src/main/java/com/example/shelf/bookmarks/dto/CreateBookmarkRequest.java
Created src/main/java/com/example/shelf/bookmarks/dto/UpdateBookmarkRequest.java
Created src/main/java/com/example/shelf/bookmarks/exception/BookmarkNotFoundException.java
Created src/main/java/com/example/shelf/bookmarks/repository/BookmarksRepository.java
Created src/main/java/com/example/shelf/bookmarks/service/BookmarksService.java
Created src/main/java/com/example/shelf/bookmarks/controller/BookmarksController.java
Created src/test/java/com/example/shelf/bookmarks/controller/BookmarksControllerTest.java
Created src/main/resources/db/migration/V1__create_bookmarks.sql
Registered BookmarksModule in src/main/java/com/example/shelf/AppModule.java (imports)
```

That's a working resource with a `name` column. The rest of this part turns it into a bookmark:
a `url`, a `title` and an optional `note`.

## The table

Migrations in `src/main/resources/db/migration` run when the app starts, each once, in version
order. Change the generated one to the columns a bookmark needs:

```sql title="src/main/resources/db/migration/V1__create_bookmarks.sql"
-- Table for the bookmarks resource. Flyway applies it when the app starts.
create table bookmarks (
    id          uuid primary key,
    url         text not null,
    title       varchar(200) not null,
    note        text,
    version     bigint not null default 0,
    created_at  timestamp with time zone not null default now(),
    updated_at  timestamp with time zone not null default now()
);
```

Editing `V1` is fine now, because it hasn't run anywhere yet. Once a migration has run on a
database you keep, leave it alone and add a new one; you'll do that in part 3.

## The entity

An **entity** is a record that maps to a table, one component per column, in snake_case:

```java title="src/main/java/com/example/shelf/bookmarks/entity/Bookmark.java"
package com.example.shelf.bookmarks.entity;

import dev.blackmarlin.data.CreatedAt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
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
    String url,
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

- `@Id` marks the primary key. A `UUID` id left null gets a UUIDv7 on insert, which sorts by
  creation time.
- `@Version` counts updates. An update that started from an old copy is refused with 409 instead
  of overwriting someone else's change.
- `@CreatedAt` and `@UpdatedAt` are set for you.

Records can't be changed after they're made, so `withDetails` returns a copy with new values.

## The repository

The generated repository is an interface. Marlin writes its implementation at build time, as
plain JDBC you can read:

```java title="src/main/java/com/example/shelf/bookmarks/repository/BookmarksRepository.java"
package com.example.shelf.bookmarks.repository;

import com.example.shelf.bookmarks.entity.Bookmark;
import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Repository;
import java.util.UUID;

/**
 * Bookmarks in the bookmarks table. Black Marlin generates the implementation at build time:
 * findById, findAll (sorted or paged), insert, update (checks the version), deleteById and more.
 *
 * <p>Add queries by name, such as {@code List<Bookmark> findByNameContaining(String part);},
 * or with SQL, such as {@code @Query("name = :name") Optional<Bookmark> named(String name);}.
 */
@Repository
public interface BookmarksRepository extends CrudRepository<Bookmark, UUID> {
}
```

`CrudRepository` brings `findById`, `findAll`, `insert`, `update`, `deleteById` and more. In part 4
you'll add queries of your own by writing their names.

## The service

The **service** holds what the app does. It asks for the repository in its constructor, and
`BookmarksModule` provides both, so Marlin passes one in:

```java title="src/main/java/com/example/shelf/bookmarks/service/BookmarksService.java"
package com.example.shelf.bookmarks.service;

import com.example.shelf.bookmarks.dto.CreateBookmarkRequest;
import com.example.shelf.bookmarks.dto.UpdateBookmarkRequest;
import com.example.shelf.bookmarks.entity.Bookmark;
import com.example.shelf.bookmarks.exception.BookmarkNotFoundException;
import com.example.shelf.bookmarks.repository.BookmarksRepository;
import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.data.Sort;
import java.util.List;
import java.util.UUID;

@Injectable
public class BookmarksService {

    private final BookmarksRepository repository;

    public BookmarksService(BookmarksRepository repository) {
        this.repository = repository;
    }

    public List<Bookmark> findAll() {
        return repository.findAll(Sort.by("createdAt"));
    }

    public Bookmark findById(UUID id) {
        return repository.findById(id).orElseThrow(() -> new BookmarkNotFoundException(id));
    }

    public Bookmark create(CreateBookmarkRequest request) {
        return repository.insert(Bookmark.of(request.url().trim(), request.title().trim(), request.note()));
    }

    public Bookmark update(UUID id, UpdateBookmarkRequest request) {
        return repository.update(findById(id).withDetails(request.url().trim(), request.title().trim(), request.note()));
    }

    public void delete(UUID id) {
        if (!repository.deleteById(id)) {
            throw new BookmarkNotFoundException(id);
        }
    }
}
```

`findById` throws `BookmarkNotFoundException`, which the generator wrote as an
`HttpStatusException` with status 404, so a missing bookmark answers 404 wherever it's looked up.

The request records say what a client sends. `@NotBlank` is checked before the controller runs:

```java title="src/main/java/com/example/shelf/bookmarks/dto/CreateBookmarkRequest.java"
package com.example.shelf.bookmarks.dto;

import dev.blackmarlin.validation.NotBlank;

/** Checked before the controller runs; a bad request gets a 400 listing every invalid field. */
public record CreateBookmarkRequest(@NotBlank String url, @NotBlank String title, String note) {
}
```

`UpdateBookmarkRequest` is the same record under another name, so the two can change separately.

## The controller and the module

The controller maps the five routes to the service:

```java title="src/main/java/com/example/shelf/bookmarks/controller/BookmarksController.java"
package com.example.shelf.bookmarks.controller;

import com.example.shelf.bookmarks.dto.CreateBookmarkRequest;
import com.example.shelf.bookmarks.dto.UpdateBookmarkRequest;
import com.example.shelf.bookmarks.entity.Bookmark;
import com.example.shelf.bookmarks.service.BookmarksService;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Put;
import dev.blackmarlin.annotations.Status;
import java.util.List;
import java.util.UUID;

// Who may call these routes: @Public, @Authenticated, @Roles(...) or @Permission(...).
@Public
@Controller("/bookmarks")
public class BookmarksController {

    private final BookmarksService service;

    public BookmarksController(BookmarksService service) {
        this.service = service;
    }

    @Get
    public List<Bookmark> findAll() {
        return service.findAll();
    }

    @Get("/{id}")
    public Bookmark findOne(@Param UUID id) {
        return service.findById(id);
    }

    @Post
    @Status(201)
    public Bookmark create(@Body CreateBookmarkRequest request) {
        return service.create(request);
    }

    @Put("/{id}")
    public Bookmark update(@Param UUID id, @Body UpdateBookmarkRequest request) {
        return service.update(id, request);
    }

    @Delete("/{id}")
    @Status(204)
    public void delete(@Param UUID id) {
        service.delete(id);
    }
}
```

The module puts them together. It imports `DatabaseModule`, which provides the connection pool
(`Db`) the repository needs:

```java title="src/main/java/com/example/shelf/bookmarks/BookmarksModule.java"
package com.example.shelf.bookmarks;

import com.example.shelf.bookmarks.controller.BookmarksController;
import com.example.shelf.bookmarks.repository.BookmarksRepository;
import com.example.shelf.bookmarks.service.BookmarksService;
import com.example.shelf.database.DatabaseModule;
import dev.blackmarlin.annotations.Module;

@Module(
    imports = DatabaseModule.class,
    controllers = BookmarksController.class,
    providers = {BookmarksService.class, BookmarksRepository.class},
    exports = BookmarksService.class
)
public final class BookmarksModule {
}
```

`exports` makes `BookmarksService` available to modules that import `BookmarksModule`; the
repository stays private to it. A constructor that asks for a class its module neither provides
nor imports fails the build: "Add it to providers, or import a module that exports it."

## Try it

`marlin dev` applies the migration when it restarts:

```text
INFO    marlin.migrations         Applied 1 migration (V1 create bookmarks); the
database is at version 1
```

```bash
curl -X POST localhost:6275/bookmarks -H 'Content-Type: application/json' \
  -d '{"url":"https://openjdk.org/jeps/0","title":"JEP index","note":"What is coming to Java"}'
```

```json
{
  "id": "01a2b2d5-becd-7709-bf7f-6cdb29edbad3",
  "url": "https://openjdk.org/jeps/0",
  "title": "JEP index",
  "note": "What is coming to Java",
  "version": 0,
  "createdAt": "2026-12-26T14:51:22.272272Z",
  "updatedAt": "2026-12-26T14:51:22.272272Z"
}
```

`curl localhost:6275/bookmarks` lists it. A request without a title answers 400, as an
[RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem:

```json
{"type":"about:blank","title":"Bad Request","status":400,"detail":"title is required",
 "errors":[{"message":"is required","field":"title"}]}
```

To look at the rows, open the Dev UI's **SQL** section at `/_marlin` and pick the `bookmarks`
table: it opens in a tab, read-only, and **Open as SQL** turns it into a query you can change.

[![The Dev UI's SQL section with the bookmarks table open: three rows with their id, url, title and note](/img/docs/dev-ui-sql.webp)](pathname:///img/docs/dev-ui-sql.webp)

## Test it

Change the generated test to bookmarks:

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
}
```

```bash
marlin test
```

The first run downloads the Postgres image. Each test run starts a Postgres of its own, applies
the migrations and stops it afterwards, so the tests never touch your development data.

:::tip Coming from NestJS with TypeORM
| TypeORM | Black Marlin |
| --- | --- |
| `@Entity()` class | `@Table("bookmarks")` record |
| `@PrimaryGeneratedColumn('uuid')` | `@Id UUID id`, set to a UUIDv7 when null |
| `@VersionColumn`, `@CreateDateColumn` | `@Version`, `@CreatedAt` |
| `Repository<Bookmark>` | `CrudRepository<Bookmark, UUID>`, implemented at build time |
| `synchronize: true` or TypeORM migrations | Flyway SQL migrations |
:::

:::tip Coming from Spring Boot with JPA
| Spring Data JPA | Black Marlin |
| --- | --- |
| `@Entity` class with getters and setters | `@Table` record |
| `JpaRepository<Bookmark, UUID>` | `CrudRepository<Bookmark, UUID>` |
| `save(entity)` | `insert(row)` or `update(row)`: writes are explicit |
| Lazy loading, sessions, dirty checking | None: a repository call runs one SQL statement |
:::

```bash
git add -A && git commit -m "Bookmarks"
```

**Next:** [3. Validation and errors](validation-and-errors.md).
