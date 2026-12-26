---
title: "Authorization: roles, permissions and rules"
sidebar_label: Authorization
---

# Authorization: roles, permissions and rules

Every route says who may call it, with an annotation on the method or its controller; the
build fails for a route that doesn't. This page covers those annotations, rules that read the
request's data, groups of roles and permissions, and the checks that catch a route that opens up.

## Saying who may call a route

| Annotation | Who may call |
| --- | --- |
| `@Public` | Anyone, signed in or not |
| `@Authenticated` | Any signed-in caller |
| `@Roles("ADMIN")` | Signed-in callers with the role |
| `@Permission("orders:refund")` | Signed-in callers with the permission |
| `@Permission(rule = OwnsOrder.class)` | Signed-in callers the rule allows, [given the request's data](#rules-that-read-the-request) |
| `@RoleGroup("ENGINEERING")` | Signed-in callers with one of the [group's](#groups) roles |
| `@PermissionGroup("EDITOR")` | Signed-in callers with all of the group's permissions |
| `@SecondFactor(within = "PT10M")` | On top of any of the above: callers who [confirmed a second factor](second-factors.md) that recently |

```java
import static dev.blackmarlin.annotations.Match.ALL;

@Controller("/orders")
@Authenticated                                    // every route below, unless it says otherwise
public class OrdersController {

    @Get
    @Public                                       // replaces the controller's rule
    public List<Order> list() { ... }

    @Get("/{id}")
    public Order get(@Param UUID id, @CurrentUser Principal caller) { ... }

    @Delete("/{id}")
    @Roles({"ADMIN", "SUPPORT"})                  // ADMIN or SUPPORT
    public void delete(@Param UUID id) { ... }

    @Post("/{id}/refund")
    @Permission(value = {"orders:read", "orders:refund"}, match = ALL)   // both
    public void refund(@Param UUID id) { ... }
}
```

- **A list means any of its names.** Add `match = ALL` to require every one.
- **`@Roles` and `@Permission` on one route** are both required.
- **A route's own annotation replaces its controller's**, so you can open one route inside an
  `@Authenticated` controller with `@Public`.
- Ask for the exact permission a route needs, such as `orders:refund`, rather than a broad role.

Callers who aren't signed in get **401** with a `WWW-Authenticate` header and a message saying how
to sign in. Signed-in callers without the role or permission get **403**: "This route needs roles
ADMIN or SUPPORT." Both are [problem details](../overview/errors.md).

The build also catches mistakes such as `@Public` together with `@Roles`, an empty list like
`@Roles({})`, a name with stray spaces, and `@CurrentUser` on a `@Public` route, where it would
always be 401.

### Signed in by default

A route with no rule fails the build. In an app where nearly every route is for signed-in
callers, put `@Authenticated` on the root module, the one nothing imports, and it becomes the rule
for every route that doesn't say otherwise:

```java
@Authenticated                       // routes without a rule of their own: any signed-in caller
@Module(imports = {OrdersModule.class, HealthModule.class})
public class AppModule {}
```

```java
@Controller("/orders")
public class OrdersController {

    @Get
    public List<Order> list() { ... }               // signed in, from the app default

    @Get("/terms")
    @Public                                         // its own rule wins
    public String terms() { ... }
}
```

`marlin new my-api --features security --auth-default` starts an app this way, and `marlin g`
then writes controllers without an access line.

- **Only `@Authenticated` can be the default.** `@Public` on a module would open every route, and
  roles differ per feature, so both fail the build and say to put them on the controller.
- **It goes on the root module.** `@Authenticated` on a module another module imports fails the
  build and names the module to move it to.
- **It covers the root and every module it imports**, and the modules those import.
- **A rule on the controller or route still replaces it**, as it replaces a controller's.

Routes on the default say so: `marlin routes` shows `signed in (app default)`, `/openapi.json`
marks the operation with `x-marlin-access-from: app default`, and the Dev UI's routes table shows
each route's access under its handler. `marlin security diff` fails on a route that had its own
rule and now relies on the default, even when the rule was also "signed in", because that's how a
forgotten `@Roles` looks:

```
  ON DEFAULT  GET /orders  was signed in, now signed in (app default)
```

If it's intended, run `marlin security lock` and commit `access.lock.json`.

## Rules that read the request

Names say what kind of caller may call a route. Some checks also need the request: "the caller
placed this order". Write a `Rule<T>`, and name it in `@Permission(rule = ...)`:

```java
public final class OwnsOrder implements Rule<UUID> {

    private final OrdersRepository orders;

    public OwnsOrder(OrdersRepository orders) {
        this.orders = orders;
    }

    @Override
    public boolean allows(Principal caller, UUID orderId) {
        return orders.ownerOf(orderId).map(caller.subject()::equals).orElse(false);
    }
}
```

```java
@Get("/{id}")
@Permission(value = "orders:read-any", rule = OwnsOrder.class, match = ANY)   // support staff, or the owner
public Order get(@Param UUID id) { ... }

@Post("/{id}/cancel")
@Permission(value = "orders:cancel", rule = OwnsOrder.class, match = ALL)     // the permission and the owner
public void cancel(@Param UUID id) { ... }
```

The build gives the rule the route parameter of type `T`, here `id`, and fails when there is
none, or several with no `param = "id"` to choose. A rule that reads the request itself
implements `Rule<Context>`. Add the rule to the module's providers to inject what it needs; a
rule with a public no-argument constructor needs no provider.

Rules run after the parameters are bound and validated, and the generated code is plain Java:

```java
// generated: ctx is the request, id the bound parameter, ownsOrder the OwnsOrder provider
var caller = dev.blackmarlin.core.access.Principal.current(ctx).orElseThrow();
if (!(caller.hasPermission("orders:read-any")
    || ownsOrder.allows(caller, id))) {
    throw dev.blackmarlin.core.access.AccessCheck.denied("permission orders:read-any or rule OwnsOrder");
}
```

When an annotation mixes names and rules, `match` is required. "This permission or the ownership
rule" lets everyone with the permission in, so the build asks you to say `ANY` or `ALL` rather
than guess.

## Groups

A group names a set of roles or permissions once, so routes don't repeat the list. Define it on
a `static final String` constant whose value is the group's name:

```java
public final class Groups {

    @RoleGroup.Members({"BACKEND", "FRONTEND", "MOBILE"})
    public static final String ENGINEERING = "ENGINEERING";

    @PermissionGroup.Members({"posts:write", "posts:publish"})
    public static final String EDITOR = "EDITOR";

    @RoleGroup.Stored                     // members kept in the database
    public static final String ON_CALL = "ON_CALL";
}
```

```java
@Get("/deploys")
@RoleGroup(Groups.ENGINEERING)            // BACKEND, FRONTEND or MOBILE
public List<Deploy> deploys() { ... }

@Post("/posts/{id}/publish")
@PermissionGroup(Groups.EDITOR)           // posts:write and posts:publish
public void publish(@Param UUID id) { ... }
```

- **A role group is alternatives.** A caller is in it with any one of its roles.
- **A permission group is a bundle.** A caller has it with every one of its permissions.
- `@RoleGroup({...})` with several groups needs one of them; `match = ALL` needs each.
- An unknown name, or a role group used in `@PermissionGroup`, fails the build with the closest
  name. With a catalog, group members are checked against it too.
- **Stored groups** keep their members in the database, so operations staff can change them
  without a release. They need an [access source](#who-holds-what) that stores groups; an app
  with a stored group and none doesn't start.

`marlin routes` and the access map show the members: "role group ENGINEERING (BACKEND or
FRONTEND or MOBILE)", or "ON_CALL (members in database)". Prefer the exact `@Permission` on
routes, and use permission groups mainly to grant access to roles.

## A catalog of names

A typo in a role or permission makes a route nobody can call. List the names once, and the build
rejects any name that isn't in the list:

```java
@PermissionCatalog
public final class AppPermissions {
    public static final String ORDERS_READ = "orders:read";
    public static final String ORDERS_REFUND = "orders:refund";
}
```

```text
BookmarksController.java:24: error: @Permission on BookmarksController names
  "bookmarks:raed", which isn't in AppPermissions. Did you mean "bookmarks:read"? Fix the
  name, or add it to AppPermissions.
```

Routes can use the constants (`@Permission(AppPermissions.ORDERS_REFUND)`) or the plain strings.
`@RoleCatalog` does the same for roles. Without a catalog, any name is accepted. The catalog is
also written to `marlin-metadata.json`.

## Who holds what

Routes say what they require, in code. Who holds each role and permission comes from an
`AccessSource`. Without one, it's whatever the authenticator read, usually the token's claims.

`marlin add access` (after `marlin add postgres`) keeps roles and permissions in the database
instead. It adds `marlin-access`, a migration with the `marlin_*` tables, and an
`access/AccessModule` that provides `DatabaseAccessSource`. A caller then holds:

- the token's roles, plus the roles granted to their subject (the token's `sub`);
- every role those inherit (`ADMIN` inherits `SUPPORT`);
- the token's permissions, plus the permissions of all those roles, granted directly or
  through permission groups.

Grant access with `AccessAdmin`, which the module exports, or with SQL in a migration:

```java
@Injectable
public class SupportTeam {

    private final AccessAdmin admin;

    public SupportTeam(AccessAdmin admin) {
        this.admin = admin;
    }

    public void join(String userId) {
        admin.grantRole(userId, "SUPPORT");
    }
}
```

Its other calls change roles, permissions and groups:

```java
admin.grantPermission("SUPPORT", "orders:refund");
admin.inherit("ADMIN", "SUPPORT");
admin.grantPermissionGroup("WRITER", "EDITOR");
admin.addToRoleGroup("ON_CALL", "SRE");        // stored groups only
```

At startup the names the code uses (in routes, catalogs and groups) are inserted into
`marlin_roles`, `marlin_permissions` and `marlin_groups`, so an admin screen can list them. Each
caller's access is cached for `marlin.access.cache-ttl` (30 seconds by default). `AccessAdmin`
clears the cache at once on the instance it runs on, and on every other instance when the app
has [Redis](../data/redis.md); without it, other instances pick up changes when their cache expires.

To ask another system, such as a company directory, implement `AccessSource` and provide it.
An app has at most one.

## Seeing who may call what

`marlin routes` shows every route's access:

```
METHOD  PATH                 ACCESS                                     HANDLER
GET     /orders              PUBLIC                                     OrdersController.list
GET     /orders/{id}         signed in                                  OrdersController.get
DELETE  /orders/{id}         roles ADMIN or SUPPORT                     OrdersController.delete
POST    /orders/{id}/refund  permissions orders:read and orders:refund  OrdersController.refund
```

The same summary is in `marlin-metadata.json` and in `/openapi.json`, where protected operations
list their security scheme and their 401 and 403 responses. The Swagger UI at `/docs` has an
**Authorize** button with one input per authenticator: a bearer token for `JwtAuthenticator`, and
a key for an authenticator that declares an API key scheme.

## Catching routes that open up

`marlin security lock` records who may call each route in `access.lock.json`. Commit it.
`marlin security diff` compares the compiled app with that file, or with the file on a branch
using `--against main`, and exits with status 1 when a route has become more open:

```
Access changes against access.lock.json on main:
  MORE OPEN   DELETE /orders/{id}  was roles ADMIN or SUPPORT, now signed in
  NEW PUBLIC  GET /reports         PUBLIC
  TIGHTER     GET /orders          was signed in, now role USER
  NEW         POST /orders         signed in
2 routes are more open. If that's intended, run `marlin security lock` and commit access.lock.json.
```

"More open" means some caller could call the route now but couldn't before: it became public,
lost a requirement, gained a name in an ANY list, lost one from an ALL list, or a permission can
now stand in for a rule. New protected routes, tighter rules and removed routes are listed but
don't fail. Run it in CI after the build:

```bash
./gradlew build
marlin security diff --against origin/main
```

## Testing

Sign the test client in as a user with the roles or permissions a route needs, and as one
without them:

```java
package com.example.shelf.bookmarks.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class BookmarksAccessTest {

    @Test
    void signedInCallersSeeTheirBookmarks(TestClient client) {
        assertEquals(200, client.as(TestUser.of("ada")).get("/bookmarks").status());
    }

    @Test
    void strangersAreAskedToSignIn(TestClient client) {
        assertEquals(401, client.get("/bookmarks").status());
    }
}
```

`TestUser.of("ada").roles("ADMIN").permissions("orders:refund")` holds what you give it. The
`AccessTest` that `marlin new` writes checks every protected route's 401 and 403 for you; test a
rule's yes and no yourself, since it needs real data.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `permitAll()` | No guard | `@Public` |
| `authenticated()` | `@UseGuards(AuthGuard('jwt'))` | `@Authenticated` |
| `@PreAuthorize("hasRole('ADMIN')")`, `@Secured` | `@Roles('ADMIN')` with a `RolesGuard` you write | `@Roles("ADMIN")` |
| `@PreAuthorize("hasAuthority('orders:refund')")` | A permissions guard you write | `@Permission("orders:refund")` |
| `@PreAuthorize("@orders.isOwner(#id)")` | A guard reading `request.params`, or CASL | `@Permission(rule = OwnsOrder.class)` |
| `RoleHierarchy` | Code in the guard | `AccessAdmin.inherit("ADMIN", "SUPPORT")` with `marlin add access` |

The checks are annotations here too, but they're read at build time: a route without one, an
unknown permission or a rule without its parameter doesn't compile.

## When it fails

**`@Public` together with a role or permission:**

```text
HelloController.java:14: error: HelloController is @Public and also requires a signed-in
  caller. Keep @Public to let anyone call it, or remove it to require @Roles.
```

**An empty list**, which no caller could pass:

```text
BookmarksController.java:24: error: @Roles({}) on BookmarksController names nothing, so no
  caller could pass. List at least one, such as @Roles("ADMIN"), or use @Authenticated.
```

**A name with stray spaces:**

```text
BookmarksController.java:24: error: @Roles on BookmarksController has the name " ADMIN".
  Names can't be blank or start or end with spaces; use the exact name, such as
  @Roles("ADMIN").
```

**`@CurrentUser` on a public route**, where nobody is signed in:

```text
HelloController.java:19: error: @CurrentUser on HelloController.hello is always 401: the
  route is @Public, so nobody is signed in. Mark the route @Authenticated, @Roles or
  @Permission, or remove the parameter.
```

**The app default on a module something imports**, or a default other than `@Authenticated`:

```text
BookmarksModule.java:16: error: @Authenticated on BookmarksModule sets the app's default
  access rule, so it goes on the root module, which nothing imports; AppModule imports
  BookmarksModule. Move @Authenticated to the root module, such as AppModule.
```

```text
AppModule.java:12: error: @Public on AppModule would be the app's default access rule, but
  only @Authenticated can be: a public default would open every route that forgot its
  rule. Put @Public on the controllers or routes that need it, and @Authenticated on the
  root module if signed-in callers should be the default.
```

**A rule whose parameter the route doesn't have:**

```text
BookmarksController.java:34: error: OwnsBookmark reads a java.util.UUID, but
  BookmarksController.findAll has no parameter of that type. Add one, such as `@Param UUID
  id`, or change the rule's type.
```

**Names and a rule without `match`:**

```text
BookmarksController.java:39: error: @Permission on BookmarksController.findOne mixes
  permissions and rules without saying how they combine. Add match = ALL (the caller needs
  both) or match = ANY (either is enough).
```

A name missing from a catalog is shown in [A catalog of names](#a-catalog-of-names).

## Related pages

- [Authentication](sign-in.md): where the caller's roles and permissions come from
- [Guards](../overview/guards.md): checks of your own that aren't about roles or permissions
- [MFA](second-factors.md): `@SecondFactor` for sensitive routes
- [Audit events](audit-events.md): `access.denied` and every `AccessAdmin` change
