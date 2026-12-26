---
title: 4. Authentication and authorization
---

# 4. Authentication and authorization

In this part people get accounts, the bookmark routes ask callers to sign in, and each account
sees only the bookmarks it saved.

## Accounts

Two commands: `security` checks who's calling, and `accounts` keeps the users in your database.

```bash
marlin add security
git add -A && git commit -m "Add security"
marlin add accounts
```

```text
...
Created src/main/java/com/example/shelf/accounts/AccountsModule.java
Updated src/main/java/com/example/shelf/AppModule.java
Next: AccountsController (in accounts/, in the layout's controller folder) serves
POST /auth/register, token sign-in (/auth/sign-in, /auth/refresh, /auth/sign-out),
cookie sessions for browsers (POST, GET and DELETE /auth/session) and GET /auth/me;
delete the routes you don't use. Access tokens are signed with JWT_SECRET, so set it
in .env. ...
db/schema.json doesn't have the new migrations yet: run `marlin db sync` and commit
it, or the build stops and asks you to.
```

Access tokens are signed with a secret only the server knows. Make one and put it in `.env`:

```bash
echo "JWT_SECRET=$(openssl rand -base64 48)" >> .env
```

The tests already have one of their own, in `application-test.yml`. Then update the schema
snapshot, since `accounts` added two migrations:

```bash
marlin db sync
git add -A && git commit -m "Add accounts"
```

You now have these routes, in `AccountsController`, which is yours to change:

| Route | Does |
| --- | --- |
| `POST /auth/register` | Creates an account from `email` and `password` |
| `POST /auth/sign-in` | Returns an access token and a refresh token |
| `POST /auth/refresh` | Swaps a refresh token for a new pair |
| `POST /auth/session` | Signs a browser in with a cookie instead |
| `GET /auth/me` | The signed-in account |

Passwords are hashed with Argon2id, sign-in is rate limited, and repeated wrong passwords lock an
account for a while. [Accounts and sessions](../../security/accounts.md) has the details, and how
to delete the routes your clients don't use.

## Bookmarks belong to an account

Give each bookmark its owner, and make a link unique per owner rather than across everyone:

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
 * A saved link, owned by the account that saved it. Components map to snake_case columns; the
 * database sets the id (a UUIDv7 when null), the timestamps and the version.
 */
@Table("bookmarks")
@Unique({"ownerId", "url"})
public record Bookmark(
    @Id UUID id,
    String ownerId,
    String url,
    String title,
    String note,
    @Version long version,
    @CreatedAt Instant createdAt,
    @UpdatedAt Instant updatedAt) {

    public static Bookmark of(String ownerId, String url, String title, String note) {
        return new Bookmark(null, ownerId, url, title, note, 0, null, null);
    }

    public Bookmark withDetails(String url, String title, String note) {
        return new Bookmark(id, ownerId, url, title, note, version, createdAt, updatedAt);
    }
}
```

`@Unique` moved from the component to the record, where it names two components. The build now
says the table lacks `owner_id` and the new index, so draft the migration:

```bash
git add -A && git commit -m "Owners"   # marlin g asks for a clean tree
marlin g mig bookmark-owners
```

```sql title="src/main/resources/db/migration/V5__bookmark_owners.sql"
-- bookmark_owners
-- Drafted by `marlin g migration` from the difference between the @Table records and db/schema.json.
-- Review every statement: Flyway applies it once each, at startup, and nothing here is undone.
-- It drafts the foreign keys result shapes follow and the indexes @Index and @Unique declare, but
-- no other keys, indexes or constraints, and it never drops a column or a table: add what you need.
-- Bookmark.ownerId: rows that already exist get ''.
alter table bookmarks add column owner_id text not null default '';

-- @Unique on Bookmark. On a large table, use `create index concurrently` in a migration of its own.
create unique index bookmarks_owner_id_url_key on bookmarks (owner_id, url);
```

This draft needs three changes, and it's why you read them:

1. Your bookmarks from part 2 have no owner. The draft gives them `''`, which belongs to nobody;
   delete them instead.
2. `owner_id` should point at an account, with a foreign key. Drafts leave foreign keys to you.
3. The old unique index on `url` alone is still there. Nothing declares it any more, but an extra
   index isn't an error, so the draft can't know to drop it. Left in place, two people couldn't
   save the same link.

```sql title="src/main/resources/db/migration/V5__bookmark_owners.sql"
-- Each bookmark belongs to the account that saved it.

-- Bookmarks saved before accounts existed belong to nobody: remove them.
delete from bookmarks;

alter table bookmarks
    add column owner_id varchar(36) not null references marlin_accounts (id) on delete cascade;

-- An account saves a link once; two accounts can save the same link.
drop index bookmarks_url_key;
create unique index bookmarks_owner_id_url_key on bookmarks (owner_id, url);
```

`varchar(36)` matches the accounts table's id. `on delete cascade` removes an account's bookmarks
with it. Then:

```bash
marlin db sync
```

## Queries by owner

Every query now needs the owner. Write them as repository methods; Marlin reads the names and
writes the SQL at build time:

```java title="src/main/java/com/example/shelf/bookmarks/repository/BookmarksRepository.java"
package com.example.shelf.bookmarks.repository;

import com.example.shelf.bookmarks.entity.Bookmark;
import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Repository;
import dev.blackmarlin.data.Sort;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Bookmarks in the bookmarks table. Black Marlin generates the implementation at build time,
 * including the queries below, which it reads from their names.
 */
@Repository
public interface BookmarksRepository extends CrudRepository<Bookmark, UUID> {

    List<Bookmark> findByOwnerId(String ownerId, Sort sort);

    Optional<Bookmark> findByIdAndOwnerId(UUID id, String ownerId);

    long deleteByIdAndOwnerId(UUID id, String ownerId);
}
```

`findByIdAndOwnerId` becomes `where id = ? and owner_id = ?`. A name the processor can't read, or a
component that doesn't exist, fails the build and suggests the closest name. For queries a name
can't say, write SQL in `@Query`; [Queries](../../data/queries.md) shows both.

The service passes the owner to each one:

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

/** Each method takes the owner: an account only ever sees and changes its own bookmarks. */
@Injectable
public class BookmarksService {

    private final BookmarksRepository repository;

    public BookmarksService(BookmarksRepository repository) {
        this.repository = repository;
    }

    public List<Bookmark> findAll(String ownerId) {
        return repository.findByOwnerId(ownerId, Sort.by("createdAt"));
    }

    /** Someone else's bookmark is a 404, as if it didn't exist, so ids can't be probed. */
    public Bookmark findById(String ownerId, UUID id) {
        return repository.findByIdAndOwnerId(id, ownerId).orElseThrow(() -> new BookmarkNotFoundException(id));
    }

    public Bookmark create(String ownerId, CreateBookmarkRequest request) {
        return repository.insert(Bookmark.of(ownerId, request.url().trim(), request.title().trim(), request.note()));
    }

    public Bookmark update(String ownerId, UUID id, UpdateBookmarkRequest request) {
        Bookmark changed = findById(ownerId, id).withDetails(request.url().trim(), request.title().trim(), request.note());
        return repository.update(changed);
    }

    public void delete(String ownerId, UUID id) {
        if (repository.deleteByIdAndOwnerId(id, ownerId) == 0) {
            throw new BookmarkNotFoundException(id);
        }
    }
}
```

Someone else's bookmark answers 404, the same as one that doesn't exist. A 403 would tell a
stranger that the id is real.

## Who's calling

The controller changes in two ways:

```java title="src/main/java/com/example/shelf/bookmarks/controller/BookmarksController.java"
package com.example.shelf.bookmarks.controller;

import com.example.shelf.bookmarks.dto.CreateBookmarkRequest;
import com.example.shelf.bookmarks.dto.UpdateBookmarkRequest;
import com.example.shelf.bookmarks.entity.Bookmark;
import com.example.shelf.bookmarks.service.BookmarksService;
import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Put;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import java.util.List;
import java.util.UUID;

/** Signed-in callers only; each sees and changes only the bookmarks they saved. */
@Authenticated
@Controller("/bookmarks")
public class BookmarksController {

    private final BookmarksService service;

    public BookmarksController(BookmarksService service) {
        this.service = service;
    }

    @Get
    public List<Bookmark> findAll(@CurrentUser Principal caller) {
        return service.findAll(caller.subject());
    }

    @Get("/{id}")
    public Bookmark findOne(@CurrentUser Principal caller, @Param UUID id) {
        return service.findById(caller.subject(), id);
    }

    @Post
    @Status(201)
    public Bookmark create(@CurrentUser Principal caller, @Body CreateBookmarkRequest request) {
        return service.create(caller.subject(), request);
    }

    @Put("/{id}")
    public Bookmark update(@CurrentUser Principal caller, @Param UUID id, @Body UpdateBookmarkRequest request) {
        return service.update(caller.subject(), id, request);
    }

    @Delete("/{id}")
    @Status(204)
    public void delete(@CurrentUser Principal caller, @Param UUID id) {
        service.delete(caller.subject(), id);
    }
}
```

- `@Authenticated` on the class: every route needs a signed-in caller. The others are
  `@Roles("admin")`, `@Permission("bookmarks:delete")` and `@Public`.
  [Access rules](../../security/access-rules.md) covers them all, and rules that read the request.
- `@CurrentUser Principal caller` is the signed-in caller. `subject()` is the account's id, from
  the token's `sub`. It's allowed only on routes that require sign-in, so it's never null.

`marlin routes` lists who may call what:

```text
METHOD  PATH               ACCESS     HANDLER                            GUARDS  INTERCEPTORS               BODY
GET     /bookmarks         signed in  BookmarksController.findAll
GET     /bookmarks/{id}    signed in  BookmarksController.findOne
POST    /bookmarks         signed in  BookmarksController.create                                            JSON CreateBookmarkRequest
PUT     /bookmarks/{id}    signed in  BookmarksController.update                                            JSON UpdateBookmarkRequest
DELETE  /bookmarks/{id}    signed in  BookmarksController.delete
POST    /auth/register     PUBLIC     AccountsController.register                RateLimit(10/PT1H per IP)  JSON RegisterRequest
POST    /auth/sign-in      PUBLIC     AccountsController.signIn                  RateLimit(10/PT1M per IP)  JSON SignInRequest
...
GET     /hello             PUBLIC     HelloController.hello
GET     /hello/{name}      PUBLIC     HelloController.helloTo
```

## Try it

Without a token:

```bash
curl localhost:6275/bookmarks
```

```json
{
  "type": "about:blank",
  "title": "Unauthorized",
  "status": 401,
  "detail": "Sign in first: send an Authorization: Bearer <token> header, sign in for a session cookie or send an X-Api-Key header."
}
```

Register, sign in and keep the access token:

```bash
curl -X POST localhost:6275/auth/register -H 'Content-Type: application/json' \
  -d '{"email":"ada@example.com","password":"correct horse battery"}'

TOKEN=$(curl -s -X POST localhost:6275/auth/sign-in -H 'Content-Type: application/json' \
  -d '{"email":"ada@example.com","password":"correct horse battery"}' | jq -r .accessToken)
```

The sign-in answer holds `accessToken`, `refreshToken`, `tokenType` (`Bearer`) and `expiresIn`
(900 seconds). Save a bookmark as Ada:

```bash
curl -X POST localhost:6275/bookmarks -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"url":"https://openjdk.org/jeps/0","title":"JEP index","note":"What is coming to Java"}'
```

```json
{
  "id": "01a2b2e4-322d-7f6d-a5d5-aa212b8f31ad",
  "ownerId": "ec4dca27-ae9a-47de-a700-7cddbd5e04d0",
  "url": "https://openjdk.org/jeps/0",
  "title": "JEP index",
  "note": "What is coming to Java",
  "version": 0,
  "createdAt": "2026-12-26T15:07:09.292424Z",
  "updatedAt": "2026-12-26T15:07:09.292424Z"
}
```

The log shows the sign-in as an audit event, with the account and the client's address.

## Test it

The tests register real accounts, because `owner_id` must point at one:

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

/** One app serves every test in this class; each test signs in its own accounts. */
@MarlinTest(AppModule.class)
class BookmarksControllerTest {

    /** Registers an account and returns a client that calls as it. */
    static TestClient signedIn(TestClient client, String email) {
        var account = Map.of("email", email, "password", "correct horse battery");
        assertEquals(201, client.post("/auth/register", account).status());
        var tokens = client.post("/auth/sign-in", account).json(Map.class);
        return client.withHeader("Authorization", "Bearer " + tokens.get("accessToken"));
    }

    @Test
    void createsReadsUpdatesAndDeletes(TestClient client) {
        var ada = signedIn(client, "ada@bookmarks.test");
        var created = ada.post("/bookmarks", Map.of("url", "https://openjdk.org", "title", "OpenJDK"));
        assertEquals(201, created.status());
        Bookmark row = created.json(Bookmark.class);

        assertEquals("OpenJDK", ada.get("/bookmarks/" + row.id()).json(Bookmark.class).title());
        var renamed = Map.of("url", "https://openjdk.org", "title", "The OpenJDK project");
        assertEquals(200, ada.put("/bookmarks/" + row.id(), renamed).status());
        assertEquals(204, ada.delete("/bookmarks/" + row.id()).status());
        assertEquals(404, ada.get("/bookmarks/" + row.id()).status());
    }

    @Test
    void everyoneSeesOnlyTheirOwn(TestClient client) {
        var bob = signedIn(client, "bob@bookmarks.test");
        var cy = signedIn(client, "cy@bookmarks.test");
        Bookmark bobs = bob.post("/bookmarks", Map.of("url", "https://dev.java", "title", "dev.java")).json(Bookmark.class);

        assertEquals("[]", cy.get("/bookmarks").body());
        assertEquals(404, cy.get("/bookmarks/" + bobs.id()).status());
        assertEquals(404, cy.delete("/bookmarks/" + bobs.id()).status());
        // The same link is Cy's to save too.
        assertEquals(201, cy.post("/bookmarks", Map.of("url", "https://dev.java", "title", "dev.java")).status());
    }

    @Test
    void strangersAreAskedToSignIn(TestClient client) {
        assertEquals(401, client.get("/bookmarks").status());
    }

    @Test
    void rejectsAMissingTitleAndAnAddressThatIsntOnTheWeb(TestClient client) {
        var dee = signedIn(client, "dee@bookmarks.test");
        var response = dee.post("/bookmarks", Map.of("url", "openjdk.org"));
        assertEquals(400, response.status());
        assertTrue(response.body().contains("\"field\":\"title\""), response.body());
        assertTrue(response.body().contains("must start with http:// or https://"), response.body());
    }

    @Test
    void refusesTheSameAddressTwice(TestClient client) {
        var eve = signedIn(client, "eve@bookmarks.test");
        var first = Map.of("url", "https://dev.java/learn", "title", "Learn Java");
        assertEquals(201, eve.post("/bookmarks", first).status());
        var again = eve.post("/bookmarks", first);
        assertEquals(409, again.status());
        assertTrue(again.body().contains("\"field\":\"url\""), again.body());
    }
}
```

The test classes share one Postgres, and the accounts test registers `ada@example.com` too, so
these use their own addresses. `everyoneSeesOnlyTheirOwn` is the test that matters most here: it's
the one that fails if a query forgets the owner.

```bash
marlin test
git add -A && git commit -m "Bookmarks per account"
```

:::tip Coming from NestJS
| NestJS | Black Marlin |
| --- | --- |
| `@nestjs/passport` with a JWT strategy | `marlin add security`: `JwtAuthenticator` |
| `@UseGuards(AuthGuard('jwt'))` | `@Authenticated` |
| A custom `@User()` decorator | `@CurrentUser Principal` |
| Routes are open unless guarded | Routes are denied unless they say who may call |
:::

:::tip Coming from Spring Boot
| Spring Boot | Black Marlin |
| --- | --- |
| Spring Security filter chain and `SecurityFilterChain` bean | `marlin add security`; rules on the routes |
| `@PreAuthorize("isAuthenticated()")` | `@Authenticated` |
| `@AuthenticationPrincipal` | `@CurrentUser Principal` |
| `findByIdAndOwnerId` in Spring Data | The same name, implemented at build time |
:::

**Next:** [5. The TypeScript client](typescript-client.md).
