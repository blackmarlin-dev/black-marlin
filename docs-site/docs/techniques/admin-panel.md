---
title: Admin panel
---

# Admin panel

marlin-admin gives staff a back office for your `@Table` records: a list with search, filters
and sorting, and each row's details, at `/admin`. Support can look up an account or an order
without a database tool. Every read goes through the record's repository and the app's access
rules, so tenants, soft deletes, masking and encryption apply as they do in your own routes.

Nothing is shown until you write an admin class for a record, and the admin is off until
configuration turns it on. This first phase is read only; editing and actions come next
([ADR 0098](https://github.com/blackmarlin-dev/black-marlin/blob/main/docs/adr/0098-admin-screen.md)).

## Quick start

```bash
marlin add postgres security   # if the app doesn't have them yet
marlin add accounts            # staff sign in with their accounts
marlin g admin bookmark
```

```text
Updated build.gradle.kts (marlin add admin)
Updated src/main/resources/application.yml (marlin add admin)
Updated src/main/resources/application-test.yml (marlin add admin)
Updated .env.example (marlin add admin)
Created src/main/java/com/example/shelf/bookmarks/BookmarkAdmin.java
Registered BookmarkAdmin in src/main/java/com/example/shelf/bookmarks/
  BookmarksModule.java (controllers)
Note: BookmarkAdmin reads through BookmarksRepository. Staff with the admin role
  see it at /admin once marlin.admin.enabled is true; change @Roles for who else
  may
```

`marlin g admin` adds marlin-admin the first time. It writes the admin class beside the module
that provides the record's repository, and lists it in that module's controllers:

```java
package com.example.shelf.bookmarks;

import com.example.shelf.bookmarks.entity.Bookmark;
import dev.blackmarlin.admin.Admin;
import dev.blackmarlin.annotations.Roles;

@Admin(entity = Bookmark.class,
       list = {"id", "name", "createdAt", "updatedAt"},
       search = {"name"})
@Roles("admin")
public class BookmarkAdmin {
}
```

Set `ADMIN_ENABLED=true` in `.env`, start the app, and open `http://localhost:6275/admin`. Staff
sign in with their email and password; callers with the `admin` role see Bookmarks.

![The admin's Tickets screen: a dark sidebar with Tickets, Refunds and Accounts, a search box and Status and Urgent filters over a list of tickets with masked emails, newest first](/img/docs/admin-tickets.webp)

## Admin classes

An admin class describes one record's screen. The build checks every name in it against the
record, so renaming a component fails the build instead of the screen.

| `@Admin` element | Default | Does |
| --- | --- | --- |
| `entity` | required | The `@Table` record. A repository of it must be in the module's reach. |
| `label` | the table's name, as words | The screen's name for staff, such as `"Orders"`. |
| `list` | the first six components that show | The list's columns, in order. |
| `search` | none | `String` components the search box looks in. |

The detail page shows every component. Tenant and `@DeletedAt` columns are never shown: the
admin reads only the signed-in tenant's rows, and only rows that aren't deleted.

Several records, each with a screen of its own:

```bash
marlin g admin order account refund
```

## Who sees a screen

Each admin class carries its own rule, as a controller does: `@Roles`, `@Permission` with names,
`@RoleGroup` or `@PermissionGroup`. Support can have orders while only admins see refunds:

```java
@Admin(entity = Order.class, list = {"number", "status", "total", "createdAt"},
       search = {"number", "customerEmail"})
@Roles({"admin", "support"})
public class OrderAdmin {
}
```

The admin's front page lists only the screens the caller may open. Opening another one
answers `403`. Add `@SecondFactor(within = "PT15M")` to ask for a recent second factor, as on a
route.

## Search, filters and sorting

- **Search** matches any part of the text, ignoring case, in each `search` component: `hs-10`
  finds `HS-1012`. `%` and `_` are taken literally.
- **Filters** appear for enums and booleans, one drop-down each.
- **Sorting** works on components that are never null: the id, `@CreatedAt`, primitives such as
  `boolean`, and `NOT NULL` columns when the project has `db/schema.json` (`marlin db sync`
  writes it). The list starts newest first when the record has `@CreatedAt`.
- **Paging** uses a cursor, 50 rows a page, so a table of millions pages as fast as a small one.
  There are no total counts.

## Masked and encrypted values

`@Encrypt` components always show as `******`, in the list and on the detail page.
`@Mask` components show as they do in the app's responses: masked, unless the caller holds the
`unless` permission.

```java
@Table("customers")
public record Customer(
    @Id UUID id,
    String name,
    @Mask(style = Mask.Style.EMAIL, unless = "customers.read-pii") String email,
    @Encrypt String taxId) {
}
```

Support sees `a******@example.com` and `******`; staff with `customers.read-pii` see the email.

## The API

The page is one HTML file that reads a JSON API, which you can also call from a frontend of
your own:

| Route | Answers |
| --- | --- |
| `GET /admin/api` | The app's name, the caller, and the screens the caller may open |
| `GET /admin/api/<table>` | A page of rows: `q`, a filter per enum or boolean, `sort`, `dir`, `size`, `after` |
| `GET /admin/api/<table>/{id}` | One row, every component |

Values come as text, already masked. The admin's routes aren't in the OpenAPI document or the
TypeScript client, which are for the app's own callers.

## Configuration

| Key | Default | Does |
| --- | --- | --- |
| `marlin.admin.enabled` | `false` | Serves the admin. While it's false, every `/admin` route answers `404`. |
| `marlin.admin.sign-in` | `/auth/session` | Where the sign-in form posts email and password for a session cookie. |
| `app.name` | `App` | The name on the page. |

`marlin add admin` sets `enabled` from `ADMIN_ENABLED`, so each deployment decides. The page
sends a content security policy and `Cache-Control: no-store`.

## Testing

`marlin add admin` turns the admin on in `application-test.yml`. Sign test callers in with the
roles a screen names:

```java
package com.example.shelf.bookmarks;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class BookmarkAdminTest {

    @Test
    void adminsSeeBookmarksAndOthersDont(TestClient client) {
        var admin = client.as(TestUser.of("grace").roles("admin"));
        var listing = admin.get("/admin/api/bookmarks");
        assertEquals(200, listing.status(), listing.body());
        assertEquals(List.of(Map.of("name", "bookmarks", "label", "Bookmarks")),
            admin.get("/admin/api").json(Map.class).get("screens"));

        var reader = client.as(TestUser.of("ada"));
        assertEquals(403, reader.get("/admin/api/bookmarks").status());
    }
}
```

Tests start their own Postgres, so the list reads real rows: insert some through the
repository, then check what each role sees.

## Coming from Django, Rails or Laravel

| Django | Rails | Laravel | Black Marlin |
| --- | --- | --- | --- |
| `admin.site.register(Order)` | An Avo or ActiveAdmin resource | A Filament or Nova resource | `marlin g admin Order` |
| `list_display` | `index` fields | `table()` columns | `@Admin(list = ...)` |
| `search_fields` | `search` | `searchable()` | `@Admin(search = ...)` |
| `list_filter` | `filters` | `filters()` | Enums and booleans, automatically |
| `is_staff` and permissions | Pundit policies | Policies | `@Roles` or `@Permission` on the class |

## When it fails

**A name that isn't a component**, such as after a rename:

```text
BookmarkAdmin.java:16: error: @Admin on BookmarkAdmin lists "nmae", which isn't
  a component of Bookmark. Use one of: id, name, version, createdAt, updatedAt.
```

**A search on a component that isn't text**:

```text
BookmarkAdmin.java:16: error: @Admin on BookmarkAdmin searches "version", but
  search matches text and Bookmark.version is a long. Search text columns, such
  as name.
```

**An admin class without a rule**. Screens are denied by default, like routes:

```text
BookmarkAdmin.java:16: error: BookmarkAdmin doesn't say which staff may open it,
  and admin screens are denied by default. Add @Roles("admin") or
  @Permission(...) to BookmarkAdmin.
```

**`@Public` on an admin class**:

```text
BookmarkAdmin.java:16: error: BookmarkAdmin is @Public, but it shows stored
  rows, so staff must sign in. Replace @Public with @Roles("admin") or
  @Permission(...).
```

**`/admin` answers `404`.** The admin is off in this deployment:

```text
The admin is off. Set marlin.admin.enabled: true to turn it on.
```

**A screen says "You can't open this screen".** The caller is signed in, but has none of the
roles or permissions on that admin class.

## Related pages

- [Accounts](../security/accounts.md): staff accounts and the session cookie the page signs in with
- [Access rules](../security/access-rules.md): `@Roles`, `@Permission` and groups
- [Encrypted columns](../data/encrypted-columns.md) and [masking](../security/masking.md):
  `@Encrypt` and `@Mask`
- [Repositories](../data/repositories.md): the reads the admin makes, tenants included
