package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Tenants;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestUser;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** Tenants from the request's host, checked against the caller's claim (ADR 0077). */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
class SubdomainTenancyTest {

    @Test
    void theHostPicksTheTenantAndTheClaimMustAgree() {
        Tenants fromHost = Tenants.fromSubdomain("shelf.test").orClaim("tenant").knownBy(id -> !id.equals("ghost"));
        try (TestApp app = TestApp.builder(DataTestModule.class).override(Tenants.class, fromHost).start()) {
            app.get(Db.class).update("delete from notes");
            TestClient ada = app.client().as(TestUser.of("ada").claim("tenant", "acme"));

            TestResponse created = ada.withHeader("Host", "acme.shelf.test").post("/notes", Map.of("title", "roadmap"));
            assertEquals(201, created.status(), created.body());
            assertEquals("acme", created.json(Map.class).get("tenantId"));
            assertEquals(List.of("roadmap"), titles(ada.withHeader("Host", "api.shelf.test").get("/notes")),
                "on a reserved name the claim decides");

            TestResponse elsewhere = ada.withHeader("Host", "globex.shelf.test").get("/notes");
            assertEquals(403, elsewhere.status(), elsewhere.body());
            assertTrue(elsewhere.body().contains("belongs to another organisation than this address"), elsewhere.body());
            assertTrue(!elsewhere.body().contains("acme") && !elsewhere.body().contains("globex"), elsewhere.body());

            TestResponse ghost = app.client().as(TestUser.of("cy").claim("tenant", "ghost"))
                .withHeader("Host", "ghost.shelf.test").get("/notes");
            assertEquals(404, ghost.status(), ghost.body());
            TestResponse bare = app.client().as(TestUser.of("cy")).withHeader("Host", "shelf.test").get("/notes");
            assertEquals(404, bare.status(), "no tenant in the host or the token: nothing is here");
        }
    }

    @Test
    void refinementsGoAfterFromSubdomain() {
        IllegalStateException e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> Tenants.fromClaim("tenant").orClaim("org"));
        assertEquals("orClaim(...) refines tenants from the host, so it goes after Tenants.fromSubdomain(...), as in"
            + " Tenants.fromSubdomain(\"shelf.app\").orClaim(...).", e.getMessage());
    }

    private static List<Object> titles(TestResponse response) {
        assertEquals(200, response.status(), response.body());
        List<?> notes = response.json(List.class);
        return notes.stream().map(n -> (Object) ((Map<?, ?>) n).get("title")).toList();
    }
}
