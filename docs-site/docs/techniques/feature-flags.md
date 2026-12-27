---
title: Feature flags
---

# Feature flags

marlin-flags turns features on for some callers and off for others: a role, a tenant, named
accounts, or a percentage of accounts. Use it to release a feature to a few people first, or to
switch one off quickly without a deploy.

## Quick start

```bash
marlin add postgres security   # if the app doesn't have them yet
marlin add flags
```

```text
Updated build.gradle.kts
Updated src/main/resources/application.yml
Created src/main/resources/db/migration/V7__marlin_flags.sql
Created src/main/java/com/example/shelf/flags/controller/FlagsController.java
Created src/test/java/com/example/shelf/flags/controller/FlagsControllerTest.java
Created src/main/java/com/example/shelf/flags/FlagsModule.java
Updated src/main/java/com/example/shelf/AppModule.java
```

`flags/FlagsModule` provides `Flags`. Run `marlin db sync` for the new table, then put `@Flag` on
a route. It answers `404` until the flag is on for the caller:

```java
@Get("/export")
@Flag("bookmark-export")
public List<String> export(@CurrentUser Principal caller) {
    return service.findAll(caller.subject()).stream().map(Bookmark::url).toList();
}
```

Turn it on for callers with the `beta` role in `application.yml`:

```yaml
marlin:
  flags:
    bookmark-export:
      roles: [beta]
```

## Asking about a flag

Inject `Flags` where a decision depends on a flag, and ask whether it's on for the current caller:

```java
package com.example.shelf.bookmarks.service;

import com.example.shelf.bookmarks.entity.Bookmark;
import com.example.shelf.bookmarks.repository.BookmarksRepository;
import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.data.Sort;
import dev.blackmarlin.flags.Flags;
import java.util.List;

@Injectable
public class BookmarksService {

    private final BookmarksRepository repository;
    private final Flags flags;

    public BookmarksService(BookmarksRepository repository, Flags flags) {
        this.repository = repository;
        this.flags = flags;
    }

    public List<Bookmark> findAll(String ownerId) {
        Sort order = flags.on("sort-by-title") ? Sort.by("title") : Sort.by("createdAt");
        return repository.findByOwnerId(ownerId, order);
    }
}
```

`FlagsModule` exports `Flags`, so the module that provides `BookmarksService` imports it:

```java
@Module(
    imports = {DatabaseModule.class, FlagsModule.class},
    controllers = BookmarksController.class,
    providers = {BookmarksService.class, BookmarksRepository.class},
    exports = BookmarksService.class
)
public final class BookmarksModule {
}
```

A flag is decided once per request. If you ask again during the same request, you get the same
answer, even if someone changes the flag meanwhile. The change applies from the next request. A
flag nobody has set is off.

Outside a request, such as in a job working for an account, name who the flag is decided for:

```java
flags.on("sort-by-title", Caller.account(bookmark.ownerId()))
```

## Flagged routes

`@Flag` on a route or a controller makes the route answer `404` while the flag is off for the
caller, as if the route weren't there. On a controller, it covers every route in it.

The build checks the flag's name. As the app starts, it logs a warning for each `@Flag` that
names a flag nobody has set, since those routes answer `404` to everyone. The Dev UI lists them
too.

## Who a flag is on for

Flags under `marlin.flags` in configuration are fixed for the deployment:

```yaml
marlin:
  flags:
    dark-mode: true          # on for everyone
    new-checkout:
      roles: [beta]          # on for callers with the beta role,
      tenants: [acme]        # for everyone in the acme tenant,
      accounts: [user-42]    # for these accounts,
      percentage: 10         # and for 10% of the other accounts
    pricing-v2:
      everyone: true
      enabled: false         # off for everyone, whatever else it says
    internal-reports:
      everyone: true
      client: false          # left out of the client's list
```

A flag is on for a caller if any of its rules matches. `enabled: false` turns it off for everyone,
which makes it a quick kill switch.

A percentage picks accounts by a stable hash of the flag and the account:

- the same account is always in or always out, so it doesn't switch between requests;
- raising the percentage keeps every account that was already in;
- callers who aren't signed in aren't part of a percentage.

Tenant rules need the current tenant. With tenancy, add `.tenant(tenants::current)` to the builder
in `FlagsModule`.

## Changing flags at runtime

Flags in the `marlin_flags` table can change while the app runs. `FlagsController` serves them to
admins; change `@Roles` to whoever manages flags in your app:

| Route | Does |
| --- | --- |
| `GET /flags` | The caller's flags, on or off, and never the rules. In the TypeScript client, it's `api.flags.current()`. |
| `GET /flags/rules` | Every flag's rule, and whether it comes from configuration or the database. |
| `PUT /flags/{name}` | Adds or changes a database flag. Fields you leave out keep their values. |
| `DELETE /flags/{name}` | Deletes a database flag, which turns it off. |

In code, the same changes are `flags.set(name, change)` and `flags.remove(name)`.

- A flag set in configuration can't be changed this way. Change it in the configuration, or
  remove it from there to manage it at runtime.
- Every change is recorded as an `Audit` event, with who made it.
- Other instances pick up a change within 10 seconds.

In dev, the Dev UI's Flags section lists every flag. For database flags, it has buttons to turn
them on for everyone or off.

## In the frontend

```ts
const flags = await api.flags.current();   // { "dark-mode": true, "new-checkout": false }
if (flags["new-checkout"]) showNewCheckout();
```

The answer is decided for the signed-in caller and holds only names and on or off, never the
rules. Flags with `client: false` aren't in the list.

## Configuration

Each flag under `marlin.flags.<name>` is either `true` or `false` (on or off for everyone), or a
map of these settings:

| Key | Default | Does |
| --- | --- | --- |
| `enabled` | `true` | `false` turns the flag off for everyone, whatever its other rules say. |
| `everyone` | `false` | On for every caller. |
| `roles` | none | On for callers with any of these roles. |
| `accounts` | none | On for these accounts (the principal's subject). |
| `tenants` | none | On for everyone in these tenants. Needs `.tenant(...)` in `FlagsModule`. |
| `percentage` | `0` | On for this share of signed-in accounts, from 0 to 100. |
| `client` | `true` | Whether `GET /flags` and the TypeScript client list it. |
| `description` | none | Shown in `GET /flags/rules` and the Dev UI. |

Flag names use lower-case letters, digits, `-` and `_`. Database flags take the same fields in
`PUT /flags/{name}`. `Flags.builder(...).refreshEvery(...)` in `FlagsModule` sets how often
database flags are read again: 10 seconds by default.

## Testing

Set flags for tests in `application-test.yml`:

```yaml
marlin:
  flags:
    bookmark-export:
      roles: [beta]
```

Sign test callers in with the roles a flag names. To change a flag inside one test, take `Flags`
as a test parameter and set it, then remove it so other tests don't see it:

```java
package com.example.shelf.bookmarks.controller;

import static com.example.shelf.bookmarks.controller.BookmarksControllerTest.signedIn;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import com.example.shelf.bookmarks.entity.Bookmark;
import dev.blackmarlin.flags.FlagRule;
import dev.blackmarlin.flags.Flags;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class BookmarkFlagsTest {

    @Test
    void exportIsOnlyForTheBetaRole(TestClient client) {
        var beta = client.as(TestUser.of("ada").roles("beta"));
        var others = client.as(TestUser.of("bob"));

        assertEquals(200, beta.get("/bookmarks/export").status());
        assertEquals(404, others.get("/bookmarks/export").status());
    }

    @Test
    void sortsByTitleWhileTheFlagIsOn(TestClient client, Flags flags) {
        var cy = signedIn(client, "cy@flags.test");
        cy.post("/bookmarks", Map.of("url", "https://openjdk.org", "title", "OpenJDK"));
        cy.post("/bookmarks", Map.of("url", "https://dev.java", "title", "Dev.java"));

        var everyone = new FlagRule.Change(null, null, true, null, null, null, null,
            null);
        flags.set("sort-by-title", everyone);
        try {
            Bookmark[] rows = cy.get("/bookmarks").json(Bookmark[].class);
            assertEquals(List.of("Dev.java", "OpenJDK"),
                Arrays.stream(rows).map(Bookmark::title).toList());
        } finally {
            flags.remove("sort-by-title");
        }
    }
}
```

`signedIn` registers an account and signs it in, as in
[First steps](../introduction/first-steps/authentication-and-authorization.md). `FlagRule.Change` takes the
description, enabled, everyone, accounts, roles, tenants, percentage and client; `null` leaves a
setting as it is.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| Togglz, FF4J or an OpenFeature provider | An Unleash or LaunchDarkly SDK, or OpenFeature | `marlin add flags` |
| `featureManager.isActive(...)` | `client.isEnabled(...)` | `flags.on("name")` |
| `@ConditionalOnProperty`, decided once at startup | A guard that reads `ConfigService` | `@Flag("name")`, decided for each caller |
| A rollout strategy | A rollout strategy | `percentage`, by a stable hash of the account |

## When it fails

**A name the build can't accept**:

```text
BookmarksController.java:40: error: @Flag("Bookmark Export") isn't a flag name. Use
  lower-case letters, digits, '-' and '_', such as @Flag("new-checkout").
```

**A service asks for `Flags`, but its module doesn't import `FlagsModule`**:

```text
BookmarksService.java:16: error: BookmarksService needs Flags, but BookmarksModule
  doesn't provide it and none of its imports export it. Import FlagsModule, which
  exports it, into BookmarksModule.
```

**A route names a flag nobody has set.** The app starts, and every caller gets `404` from it:

```text
WARN  marlin.flags  @Flag("bookmark-export") names a flag that isn't in marlin.flags or
  the marlin_flags table, so its routes answer 404. Set the flag, or check the name.
```

**A setting with a typo**, such as `role` for `roles`. The app doesn't start:

```text
ConfigException: marlin.flags.bookmark-export.role isn't a flag setting. Use enabled,
  everyone, accounts, roles, tenants, percentage, client or description.
```

**A percentage outside 0 to 100**:

```text
ConfigException: marlin.flags.bookmark-export.percentage is 150; use 0 to 100.
```

**Changing a flag that configuration sets**, with `PUT /flags/{name}` or `flags.set`, answers
`409`:

```text
Flag bookmark-export is set in configuration (marlin.flags.bookmark-export), so it's
  fixed for this deployment. Change it there, or remove it there to change it at
  runtime.
```

## Related pages

- [Guards](../overview/guards.md): rules for who may call a route at all
- [Audit events](../security/audit-events.md): where flag changes are recorded
- [TypeScript client](../apis/typescript-client.md): `api.flags.current()`
- [Dev mode](../fundamentals/dev-mode.md): the Dev UI's Flags section
