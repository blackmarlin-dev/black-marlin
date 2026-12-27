---
title: Sign-in with Auth0
description: An API that accepts Auth0 access tokens, with Auth0 permissions and roles on its routes, tested with signed tokens.
---

# Sign-in with Auth0

Your users sign in with Auth0 in a web or mobile app, and the app calls your API with the access
token Auth0 gives it. This recipe makes the API check those tokens, open routes by the
permissions and roles you assign in Auth0, and test all of it with signed tokens, without a
network call to Auth0.

It extends the notes API from the [multi-tenant SaaS API](multi-tenant-saas-api.md) recipe, where
the organisation comes from the `org_id` claim that Auth0 Organizations adds. Any app made with
`marlin new --features security` (or `marlin add security`) works the same way.

You'll use:

- `auth.issuer-uri` and `auth.audience` ([sign-in](../security/sign-in.md));
- `rolesClaim(...)` for Auth0's namespaced roles claim;
- `@Permission` and `@Roles` on routes ([access rules](../security/access-rules.md));
- `StubOidcProvider.accessToken(...)` from marlin-testing.

## Set up Auth0

In the Auth0 dashboard:

1. **Applications → APIs → Create API.** Name it Notes and give it the identifier
   `https://api.notes.example.com`. The identifier is the audience: Auth0 puts it in each
   token's `aud`, and the API refuses tokens meant for any other API.
2. In the API's **Settings**, turn on **Enable RBAC** and **Add Permissions in the Access
   Token**. Auth0 then lists the caller's permissions in a `permissions` claim, which is the
   claim Marlin reads by default.
3. In **Permissions**, add `read:notes` and `write:notes`.
4. **User Management → Roles:** create `member` with both permissions and `support` with
   none, and assign them to users.
5. Auth0 doesn't put role names in access tokens by itself. Add a post-login Action under
   **Actions → Triggers**:

```js
exports.onExecutePostLogin = async (event, api) => {
  if (event.authorization) {
    api.accessToken.setCustomClaim(
      'https://notes.example.com/roles', event.authorization.roles);
  }
};
```

Custom claims need a namespace that looks like a URL, so the claim is
`https://notes.example.com/roles`, not `roles`. With **Organizations** turned on for the
application, users sign in to an organisation and tokens carry its ID in `org_id`.

## Point the app at your tenant

Put the tenant's domain and the API identifier in `.env`, and leave `JWT_SECRET` empty:

```bash title=".env"
JWT_SECRET=
AUTH_ISSUER_URI=https://notes-demo.us.auth0.com/
AUTH_AUDIENCE=https://api.notes.example.com
```

Keep the slash at the end of the issuer: Auth0's tokens carry it in `iss`, and the issuer must
match exactly. `application.yml` already reads these:

```yaml title="src/main/resources/application.yml"
auth:
  jwt-secret: ${JWT_SECRET:}
  issuer-uri: ${AUTH_ISSUER_URI:}
  audience: ${AUTH_AUDIENCE:}
```

At the first request, Marlin reads the tenant's `/.well-known/openid-configuration` and fetches
its signing keys. It then fetches them again every 10 minutes, or sooner when a token names a key
it hasn't seen, so key rotation in Auth0 needs nothing from you.

## Read roles from Auth0's claim

`marlin add security` wrote `AuthModule`. Tell it where the roles are:

```java title="src/main/java/com/example/notes/auth/AuthModule.java"
package com.example.notes.auth;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.security.JwtAuthenticator;

/** Checks Auth0 access tokens: auth.issuer-uri is the tenant, auth.audience this API. */
@Module
public final class AuthModule {

    /** Roles are in a claim an Auth0 Action adds; permissions are in "permissions". */
    @Provides
    static JwtAuthenticator jwt(Config config) {
        return JwtAuthenticator.builder()
            .fromConfig(config, "auth")
            .rolesClaim("https://notes.example.com/roles")
            .build();
    }
}
```

Permissions need no setting, because Auth0 and Marlin both call the claim `permissions`.

## Open routes by permission

Reading notes needs `read:notes`, and changing them needs `write:notes`. A `@Permission` on a
method replaces the one on the class:

```java title="src/main/java/com/example/notes/notes/controller/NotesController.java"
@Permission("read:notes")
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
    @Permission("write:notes")
    public Note create(@CurrentUser Principal caller, @Body CreateNoteRequest request) {
        return service.create(caller.subject(), request);
    }

    @Put("/{id}")
    @Permission("write:notes")
    public Note update(@Param UUID id, @Body UpdateNoteRequest request) {
        return service.update(id, request);
    }

    @Delete("/{id}")
    @Status(204)
    @Permission("write:notes")
    public void delete(@Param UUID id) {
        service.delete(id);
    }
}
```

`SupportController` keeps `@Roles("support")` from the first recipe, and that role now comes from
the Action's claim. `marlin routes` shows each route's rule (the GUARDS and BODY columns are
cut here):

```text
METHOD  PATH                  ACCESS                  HANDLER
GET     /hello                PUBLIC                  HelloController.hello
GET     /notes                permission read:notes   NotesController.findAll
GET     /notes/{id}           permission read:notes   NotesController.findOne
POST    /notes                permission write:notes  NotesController.create
PUT     /notes/{id}           permission write:notes  NotesController.update
DELETE  /notes/{id}           permission write:notes  NotesController.delete
GET     /support/note-counts  role support            SupportController.noteCounts
```

## Test with signed tokens

`TestUser` is the quick way to test access rules, but it skips the token itself. To test what
Auth0 will send, start `StubOidcProvider`: it serves discovery and keys like a tenant does, and
`accessToken(user, audience)` signs a token for your API. Point the app at it with
`TestApp.builder(...).property(...)`:

```java title="src/test/java/com/example/notes/auth/Auth0TokensTest.java"
package com.example.notes.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.notes.AppModule;
import dev.blackmarlin.testing.StubOidcProvider;
import dev.blackmarlin.testing.StubOidcProvider.User;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestClient;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Signed tokens, checked the way Auth0's are: discovery, keys, issuer and audience. */
class Auth0TokensTest {

    static final String API = "https://api.notes.example.com";
    static final String ROLES = "https://notes.example.com/roles";
    static StubOidcProvider auth0;
    static TestApp app;

    @BeforeAll
    static void start() {
        auth0 = StubOidcProvider.start();
        app = TestApp.builder(AppModule.class)
            .property("auth.jwt-secret", "")
            .property("auth.issuer-uri", auth0.issuer())
            .property("auth.audience", API)
            .start();
    }

    @AfterAll
    static void stop() {
        app.close();
        auth0.close();
    }

    static TestClient as(User user, String audience) {
        String token = auth0.accessToken(user, audience);
        return app.client().withHeader("Authorization", "Bearer " + token);
    }

    static User member(String subject, String org, String... permissions) {
        return auth0.user(subject)
            .claim("org_id", org)
            .claim("permissions", List.of(permissions));
    }

    @Test
    void permissionsFromTheTokenOpenTheRoutes() {
        var reader = as(member("auth0|lin", "acme", "read:notes"), API);
        assertEquals(200, reader.get("/notes").status());
        assertEquals(403, reader.post("/notes", Map.of("title", "Hi")).status());

        var writer = as(member("auth0|ada", "acme", "read:notes", "write:notes"), API);
        var created = writer.post("/notes", Map.of("title", "Hi"));
        assertEquals(201, created.status(), created.body());
        assertTrue(created.body().contains("\"author\":\"auth0|ada\""), created.body());
    }

    @Test
    void rolesComeFromTheNamespacedClaim() {
        var sue = auth0.user("auth0|sue").claim(ROLES, List.of("support"));
        assertEquals(200, as(sue, API).get("/support/note-counts").status());

        var sam = auth0.user("auth0|sam");
        assertEquals(403, as(sam, API).get("/support/note-counts").status());
    }

    @Test
    void aTokenForAnotherApiIsRefused() {
        var ada = member("auth0|ada", "acme", "read:notes");
        var response = as(ada, "https://billing.example.com").get("/notes");
        assertEquals(401, response.status());
        assertTrue(response.body().contains("isn't for this API"), response.body());
    }

    @Test
    void aTokenWithoutAnOrganisationIsRefused() {
        var sam = auth0.user("auth0|sam").claim("permissions", List.of("read:notes"));
        assertEquals(403, as(sam, API).get("/notes").status());
    }
}
```

These tests go through the same checks as production: discovery, the RS256 signature, `iss`,
`aud`, `exp`, and the roles and permissions claims. The other tests keep using `TestUser`, now
with permissions, such as `TestUser.of("ada").claim("org_id", "acme").permissions("read:notes",
"write:notes")`.

## Call it from a frontend

The frontend asks Auth0 for a token for this API by passing the audience, and the
[TypeScript client](../apis/typescript-client.md) sends it with each call through `bearer(...)`,
which takes a function that returns the token or a promise of it:

```ts
import { createAuth0Client } from "@auth0/auth0-spa-js";
import { bearer, createClient } from "./api";

const auth0 = await createAuth0Client({
  domain: "notes-demo.us.auth0.com",
  clientId: "<the SPA application's client ID>",
  authorizationParams: {
    audience: "https://api.notes.example.com",
    redirect_uri: window.location.origin,
  },
});

const api = createClient({
  baseUrl: "https://api.notes.example.com",
  auth: bearer(() => auth0.getTokenSilently()),
});
```

Without the audience, Auth0 returns a token for its own userinfo endpoint, and the API refuses
it with a 401 that says the token isn't for this API.

## Coming from Spring or NestJS

| You might use | Here |
| --- | --- |
| `spring.security.oauth2.resourceserver.jwt.issuer-uri` | `auth.issuer-uri` |
| An `AudienceValidator` added to the `JwtDecoder` | `auth.audience`; the app won't start without it |
| A `JwtAuthenticationConverter` for the roles claim | `rolesClaim("https://notes.example.com/roles")` |
| `@PreAuthorize("hasAuthority('SCOPE_read:notes')")` | `@Permission("read:notes")` |
| NestJS `passport-jwt` with `jwks-rsa` and a `PermissionsGuard` | `auth.issuer-uri` and `@Permission` |

## When it fails

An issuer without an audience stops the app at startup, saying what to add:

```text
ERROR  marlin  Couldn't start: JwtAuthenticator with issuerUri needs audience(...), the
               API's name in the token's aud claim (auth.audience), so tokens issued for
               other APIs are refused. If the provider issues tokens for this API only,
               call anyAudience().
```

A token for another API is a 401 whose `detail` names the audience it expected: "Invalid
bearer token: the token isn't for this API (aud doesn't include
https://api.notes.example.com)."

- **An issuer without the trailing slash** fails discovery, so requests get a 503 whose detail
  ends "the discovery document's issuer is https://notes-demo.us.auth0.com/, not
  https://notes-demo.us.auth0.com; use exactly the issuer your tokens carry in iss".
- **Auth0 can't be reached** before any keys were fetched: requests get a 503 rather than a
  misleading 401, and Marlin asks again at most every 30 seconds. Keys it already has keep
  working.
- **A route answers 403 for a user with the role:** the Action isn't adding the claim, or
  `rolesClaim` names another one. Decode the token at jwt.io, or another decoder you trust, and
  compare the claim names.

## Related pages

- [Sign-in](../security/sign-in.md): every key source and what's checked
- [Access rules](../security/access-rules.md): `@Permission`, `@Roles` and typed rules
- [OAuth2 and OIDC sign-in](../security/social-sign-in.md): when the API itself signs users in
- [Multi-tenant SaaS API](multi-tenant-saas-api.md)
- [Testing](../overview/testing.md)
