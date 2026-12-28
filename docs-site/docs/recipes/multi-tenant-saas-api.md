---
title: Multi-tenant SaaS API
description: One database shared by many organisations, where every query sees only the caller's organisation.
---

# Multi-tenant SaaS API

This recipe builds a notes API for a SaaS product. Many organisations share one Postgres
database, and each signed-in caller works in their own organisation: they can't read, change or
delete another organisation's notes, even by guessing an ID. A support team can still see counts
across every organisation, and each time they do, it's recorded.

The tenant is the `org_id` claim of the caller's token, which is the claim Auth0 Organizations
puts in access tokens. Any identity provider that puts the organisation in a claim works the same
way.

You'll use:

- `@TenantId` on the entity and `Tenants` in a module ([multi-tenancy](../data/entities.md#multi-tenancy));
- `@Authenticated` and `@Roles` routes ([access rules](../security/access-rules.md));
- `tenants.runAs` for work outside requests, and `tenants.acrossTenants` for the support view;
- `TestUser.claim` to test two organisations side by side.

## Create the app

```bash
marlin new notes --package com.example.notes --db postgres --features security
cd notes
marlin g res notes
```

`marlin g res` writes the entity, repository, service, controller, DTOs, a migration and a test.
The steps below change them.

## Mark the tenant column

Add a `@TenantId` component to the entity. Leave it null when you create a note: `insert` fills
in the caller's organisation.

```java title="src/main/java/com/example/notes/notes/entity/Note.java"
package com.example.notes.notes.entity;

import dev.blackmarlin.data.CreatedAt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import dev.blackmarlin.data.TenantId;
import dev.blackmarlin.data.UpdatedAt;
import dev.blackmarlin.data.Version;
import java.time.Instant;
import java.util.UUID;

/** A note that belongs to one organisation; queries only ever see the caller's. */
@Table("notes")
public record Note(
    @Id UUID id,
    @TenantId String orgId,
    String title,
    String body,
    String author,
    @Version long version,
    @CreatedAt Instant createdAt,
    @UpdatedAt Instant updatedAt) {

    public static Note by(String author, String title, String body) {
        return new Note(null, null, title, body, author, 0, null, null);
    }

    public Note withText(String title, String body) {
        return new Note(id, orgId, title, body, author, version, createdAt, updatedAt);
    }
}
```

The migration gets an `org_id` column and an index that starts with it, because every query now
filters by it:

```sql title="src/main/resources/db/migration/V1__create_notes.sql"
create table notes (
    id          uuid primary key,
    org_id      varchar(64) not null,
    title       varchar(200) not null,
    body        text,
    author      varchar(200) not null,
    version     bigint not null default 0,
    created_at  timestamp with time zone not null default now(),
    updated_at  timestamp with time zone not null default now()
);

create index notes_org_created on notes (org_id, created_at);
```

## Say where the tenant comes from

Provide `Tenants` next to the database, and export it so services can use it:

```java title="src/main/java/com/example/notes/database/DatabaseModule.java"
package com.example.notes.database;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Tenants;

/** The app's database, and which organisation each request works in. */
@Module(exports = {Db.class, Tenants.class})
public final class DatabaseModule {

    @Provides
    static Db db(Config config) {
        return Db.builder().fromConfig(config, "db").build();
    }

    /** The organisation is the org_id claim of the caller's token. */
    @Provides
    static Tenants tenants() {
        return Tenants.fromClaim("org_id");
    }
}
```

That's the whole of the isolation. Every generated query of `Note` now filters by the current
organisation, including `findById`, `update` and `deleteById`. A note of another organisation
behaves as if it didn't exist, so another organisation gets a 404, not a 403 that would confirm
the ID is real.

To take the tenant from somewhere else, such as a header your gateway sets after checking it,
use `Tenants.from(ctx -> ...)`, which returns an `Optional<String>`. For an address per organisation, such as
`acme.shelf.app`, see [Tenants from subdomains](../data/tenants-from-subdomains.md).

## The repository

Name-derived queries are filtered for you. A full SQL statement has to say what it does about
tenants, and here the support count reads every organisation on purpose:

```java title="src/main/java/com/example/notes/notes/repository/NotesRepository.java"
package com.example.notes.notes.repository;

import com.example.notes.notes.entity.Note;
import com.example.notes.notes.entity.OrgCount;
import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Query;
import dev.blackmarlin.data.Repository;
import java.util.List;
import java.util.UUID;

@Repository
public interface NotesRepository extends CrudRepository<Note, UUID> {

    List<Note> findByTitleContaining(String part);

    @Query(value = """
        select org_id, count(*) as notes from notes
        group by org_id order by org_id""", acrossTenants = true)
    List<OrgCount> countsByOrg();
}
```

`OrgCount` is a plain record, `record OrgCount(String orgId, long notes)`. A query marked
`acrossTenants = true` only runs inside `tenants.acrossTenants(...)`, so a caller can't reach it
by accident.

## The service

The service uses the repository as if there were one organisation. Only the support count names
a reason for crossing them:

```java title="src/main/java/com/example/notes/notes/service/NotesService.java"
@Injectable
public class NotesService {

    private final NotesRepository repository;
    private final Tenants tenants;

    public NotesService(NotesRepository repository, Tenants tenants) {
        this.repository = repository;
        this.tenants = tenants;
    }

    public List<Note> findAll() {
        return repository.findAll(Sort.by("createdAt"));
    }

    public List<Note> search(String part) {
        return repository.findByTitleContaining(part);
    }

    public Note findById(UUID id) {
        return repository.findById(id).orElseThrow(() -> new NoteNotFoundException(id));
    }

    public Note create(String author, CreateNoteRequest request) {
        return repository.insert(Note.by(author, request.title().trim(), request.body()));
    }

    public Note update(UUID id, UpdateNoteRequest request) {
        var note = findById(id).withText(request.title().trim(), request.body());
        return repository.update(note);
    }

    public void delete(UUID id) {
        if (!repository.deleteById(id)) {
            throw new NoteNotFoundException(id);
        }
    }

    /** Every organisation's note count, for the support team. */
    public List<OrgCount> countsByOrg() throws Exception {
        return tenants.acrossTenants("support dashboard", repository::countsByOrg);
    }
}
```

## The controllers

Notes need a signed-in caller. The author is the caller's subject, so a request body can't set
it:

```java title="src/main/java/com/example/notes/notes/controller/NotesController.java"
package com.example.notes.notes.controller;

import com.example.notes.notes.dto.CreateNoteRequest;
import com.example.notes.notes.dto.UpdateNoteRequest;
import com.example.notes.notes.entity.Note;
import com.example.notes.notes.service.NotesService;
import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Put;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import java.util.List;
import java.util.UUID;

@Authenticated
@Controller("/notes")
public class NotesController {

    private final NotesService service;

    public NotesController(NotesService service) {
        this.service = service;
    }

    @Get
    public List<Note> findAll(@Query("q") String q) {
        return q == null ? service.findAll() : service.search(q);
    }

    @Get("/{id}")
    public Note findOne(@Param UUID id) {
        return service.findById(id);
    }

    @Post
    @Status(201)
    public Note create(@CurrentUser Principal caller, @Body CreateNoteRequest request) {
        return service.create(caller.subject(), request);
    }

    @Put("/{id}")
    public Note update(@Param UUID id, @Body UpdateNoteRequest request) {
        return service.update(id, request);
    }

    @Delete("/{id}")
    @Status(204)
    public void delete(@Param UUID id) {
        service.delete(id);
    }
}
```

The support view needs the `support` role:

```java title="src/main/java/com/example/notes/notes/controller/SupportController.java"
@Roles("support")
@Controller("/support")
public class SupportController {

    private final NotesService service;

    public SupportController(NotesService service) {
        this.service = service;
    }

    @Get("/note-counts")
    public List<OrgCount> noteCounts() throws Exception {
        return service.countsByOrg();
    }
}
```

Add `SupportController` to the `controllers` of `NotesModule`. `marlin routes` shows who may
call what (the GUARDS and BODY columns are cut here):

```text
METHOD  PATH                  ACCESS        HANDLER
GET     /notes                signed in     NotesController.findAll
GET     /notes/{id}           signed in     NotesController.findOne
POST    /notes                signed in     NotesController.create
PUT     /notes/{id}           signed in     NotesController.update
DELETE  /notes/{id}           signed in     NotesController.delete
GET     /support/note-counts  role support  SupportController.noteCounts
GET     /hello                PUBLIC        HelloController.hello
```

## Test two organisations

`TestUser.claim` gives a test caller the claim a real token would carry. Each test asks one
organisation to do something and checks that the other can't see it:

```java title="src/test/java/com/example/notes/notes/controller/NotesControllerTest.java"
package com.example.notes.notes.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.notes.AppModule;
import com.example.notes.notes.entity.Note;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class NotesControllerTest {

    static final TestUser ADA = TestUser.of("ada").claim("org_id", "acme");
    static final TestUser LIN = TestUser.of("lin").claim("org_id", "globex");
    static final TestUser SUE = TestUser.of("sue").roles("support");

    @Test
    void anOrganisationSeesOnlyItsOwnNotes(TestClient client) {
        var created = client.as(ADA).post("/notes", Map.of("title", "Q3 plan"));
        assertEquals(201, created.status());
        Note note = created.json(Note.class);
        assertEquals("acme", note.orgId());
        assertEquals("ada", note.author());

        var path = "/notes/" + note.id();
        var lin = client.as(LIN);
        assertEquals(404, lin.get(path).status());
        assertEquals(404, lin.put(path, Map.of("title", "Mine now")).status());
        assertEquals(404, lin.delete(path).status());
        assertFalse(lin.get("/notes").body().contains(note.id().toString()));

        assertEquals("Q3 plan", client.as(ADA).get(path).json(Note.class).title());
    }

    @Test
    void aTokenWithoutAnOrganisationIsRefused(TestClient client) {
        var response = client.as(TestUser.of("sam")).get("/notes");
        assertEquals(403, response.status());
        assertTrue(response.body().contains("'org_id' claim"), response.body());
    }

    @Test
    void supportSeesEveryOrganisationsCount(TestClient client) {
        client.as(ADA).post("/notes", Map.of("title", "One"));
        client.as(LIN).post("/notes", Map.of("title", "Two"));

        assertEquals(403, client.as(ADA).get("/support/note-counts").status());
        var counts = client.as(SUE).get("/support/note-counts");
        assertEquals(200, counts.status());
        assertTrue(counts.body().contains("\"orgId\":\"acme\""), counts.body());
        assertTrue(counts.body().contains("\"orgId\":\"globex\""), counts.body());
    }
}
```

The repository can be tested the way a nightly job would use it, outside any request:

```java title="src/test/java/com/example/notes/notes/repository/NotesRepositoryTest.java"
package com.example.notes.notes.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.notes.AppModule;
import com.example.notes.notes.entity.Note;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.data.DataException;
import dev.blackmarlin.data.Tenants;
import dev.blackmarlin.testing.MarlinTest;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class NotesRepositoryTest {

    @Test
    void jobsNameTheOrg(NotesRepository notes, Tenants tenants) throws Exception {
        tenants.runAs("acme", () -> notes.insert(Note.by("import", "Imported", null)));
        tenants.runAs("globex", () -> notes.insert(Note.by("import", "Other", null)));

        var acme = tenants.runAs("acme", notes::findAll);
        assertTrue(acme.stream().allMatch(note -> note.orgId().equals("acme")));
        assertTrue(acme.stream().anyMatch(note -> note.title().equals("Imported")));
    }

    @Test
    void aRowOfAnotherOrganisationCantBeWritten(NotesRepository notes, Tenants tenants) {
        var theirs = new Note(null, "globex", "Sneaky", null, "ada", 0, null, null);
        var refused = assertThrows(HttpStatusException.class,
            () -> tenants.runAs("acme", () -> notes.insert(theirs)));
        assertEquals(403, refused.status());
    }

    @Test
    void outsideARequestTheOrganisationMustBeNamed(NotesRepository notes) {
        assertThrows(DataException.class, notes::findAll);
    }
}
```

The test classes share one Postgres, so assert on what a test made rather than on counts.
`marlin test` runs them, and the generated `AccessTest` also checks that every protected route
refuses a caller without a token.

## Run it

Start the app with `marlin dev` and call it with a token for each organisation. With Auth0 the
tokens come from your sign-in, as in [sign-in with Auth0](auth0-sign-in.md). For a quick local
try, set `JWT_SECRET` in `.env` and sign HS256 tokens carrying `sub` and `org_id` with any JWT
tool; `$ADA` below is one with `org_id` set to `acme`.

```bash
curl -s -X POST localhost:6275/notes -H "Authorization: Bearer $ADA" \
  -H 'Content-Type: application/json' \
  -d '{"title":"Q3 plan","body":"Ship the importer."}'
```

```text
{"id":"01a2b698-3158-7a5a-8afb-1419461ff5e5","orgId":"acme","title":"Q3 plan",
 "body":"Ship the importer.","author":"ada","version":0, ...}
```

The same ID with globex's token is a 404, and globex's list is `[]`. The support call is logged
as an audit event with its reason:

```text
INFO  marlin.audit  tenancy.across-tenants success  actor=sue
                    request=GET /support/note-counts ip=127.0.0.1 reason=support dashboard
```

## Coming from Spring or NestJS

| You might use | Here |
| --- | --- |
| Hibernate's `@TenantId` and a `CurrentTenantIdentifierResolver` | `@TenantId` on the record and `Tenants.fromClaim(...)` |
| A Hibernate filter or a `where tenant_id = ?` in every query | Generated queries filter for you; full SQL must filter or say `acrossTenants = true` |
| NestJS request-scoped providers or a `ContextIdStrategy` per tenant | One `Tenants` provider; the tenant is read from the request as it runs |
| A scheduled job that sets a thread-local tenant | `tenants.runAs("acme", () -> ...)` |

## When it fails

A caller whose token has no `org_id` claim gets a 403, and the request line in the log says
why:

```text
GET  /notes  403  0.7 ms  This request has no tenant, so tenant-scoped data can't be
                          used. The tenant comes from the signed-in caller's 'org_id'
                          claim.
```

A full-SQL query that neither filters by the tenant nor says it reads every tenant fails the
build:

```text
NotesRepository.java:19: error: @Query on countsByOrg doesn't filter by tenant, but
Note is tenant-scoped. Add org_id = :tenant to the SQL, or set acrossTenants = true if
it's meant to read every tenant (calls then need tenants.acrossTenants).
```

Calling a repository from a job without naming the organisation throws: "No tenant:
tenant-scoped data was used outside a request. Name the tenant with tenants.runAs(tenantId, ()
-> ...), or use tenants.acrossTenants(reason, () -> ...) to work on every tenant."

Writing a row whose `orgId` names another organisation is a 403: "Can't write a Note of tenant
globex while working for tenant acme. Leave orgId empty to use the current tenant."

## Related pages

- [Entities: multi-tenancy](../data/entities.md#multi-tenancy)
- [Access rules](../security/access-rules.md)
- [Audit events](../security/audit-events.md)
- [Testing](../overview/testing.md)
- [Sign-in with Auth0](auth0-sign-in.md)
