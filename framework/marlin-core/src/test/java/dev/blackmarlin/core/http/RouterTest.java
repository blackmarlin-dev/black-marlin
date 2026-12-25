package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RouterTest {

    private static Route route(HttpMethod method, String path, String source) {
        return new Route(method, path, List.of(), ctx -> { }, source, false);
    }

    @Test
    void matchesPathParameters() {
        Router router = new Router();
        router.add(route(HttpMethod.GET, "/users/{id}", "A#one"));
        var match = router.match(HttpMethod.GET, "/users/42").orElseThrow();
        assertEquals("42", match.params().get("id"));
    }

    @Test
    void prefersLiteralSegments() {
        Router router = new Router();
        router.add(route(HttpMethod.GET, "/users/{id}", "A#one"));
        router.add(route(HttpMethod.GET, "/users/me", "A#me"));
        assertEquals("A#me", router.match(HttpMethod.GET, "/users/me").orElseThrow().route().source());
    }

    @Test
    void prefersLiteralSegmentsInRoutesWithParametersWhicheverCameFirst() {
        Router router = new Router();
        router.add(route(HttpMethod.GET, "/stars/{owner}/{repo}", "A#repo"));
        router.add(route(HttpMethod.GET, "/stars/totals/{user}", "A#totals"));
        router.add(route(HttpMethod.GET, "/stars/{owner}/latest", "A#latest"));
        assertEquals("A#totals", router.match(HttpMethod.GET, "/stars/totals/ann").orElseThrow().route().source());
        assertEquals("A#latest", router.match(HttpMethod.GET, "/stars/ann/latest").orElseThrow().route().source());
        assertEquals("A#repo", router.match(HttpMethod.GET, "/stars/ann/hello").orElseThrow().route().source());
    }

    @Test
    void rejectsConflictingRoutesNamingBothSources() {
        Router router = new Router();
        router.add(route(HttpMethod.GET, "/users/{id}", "A#one"));
        var error = assertThrows(IllegalStateException.class, () -> router.add(route(HttpMethod.GET, "/users/{userId}", "B#two")));
        assertTrue(error.getMessage().contains("A#one") && error.getMessage().contains("B#two"));
    }

    @Test
    void literalRoutesBeatParameterRoutesDeclaredBefore() {
        Router router = new Router();
        router.add(route(HttpMethod.GET, "/users/{id}", "A#one"));
        router.add(route(HttpMethod.GET, "/users/{id}/{tab}", "A#tab"));
        router.add(route(HttpMethod.GET, "/users/me/posts", "A#posts"));
        assertEquals("A#posts", router.match(HttpMethod.GET, "/users/me/posts").orElseThrow().route().source());
        assertEquals(Map.of(), router.match(HttpMethod.GET, "/users/me/posts").orElseThrow().params());
        assertEquals(Map.of("id", "ann", "tab", "posts"), router.match(HttpMethod.GET, "/users/ann/posts").orElseThrow().params());
    }

    @Test
    void matchesOnlyRoutesWithTheSameNumberOfSegments() {
        Router router = new Router();
        router.add(route(HttpMethod.GET, "/users/{id}", "A#one"));
        router.add(route(HttpMethod.GET, "/", "A#root"));
        assertTrue(router.match(HttpMethod.GET, "/users").isEmpty());
        assertTrue(router.match(HttpMethod.GET, "/users/42/more").isEmpty());
        assertTrue(router.match(HttpMethod.GET, "/people/42").isEmpty());
        assertTrue(router.match(HttpMethod.GET, "/a/b/c/d/e/f/g").isEmpty());
        assertEquals("A#root", router.match(HttpMethod.GET, "/").orElseThrow().route().source());
    }

    @Test
    void normalizesPathsGivenWithEmptyOrTrailingSegments() {
        Router router = new Router();
        router.add(route(HttpMethod.GET, "/users/{id}", "A#one"));
        router.add(route(HttpMethod.GET, "/health/", "A#health"));
        assertEquals("42", router.match(HttpMethod.GET, "//users///42/").orElseThrow().params().get("id"));
        assertEquals("A#health", router.match(HttpMethod.GET, "health").orElseThrow().route().source());
        assertEquals("A#health", router.match(HttpMethod.GET, "/health").orElseThrow().route().source());
    }

    @Test
    void headFallsBackToGet() {
        Router router = new Router();
        router.add(route(HttpMethod.GET, "/users/{id}", "A#one"));
        router.add(route(HttpMethod.GET, "/health", "A#health"));
        router.add(route(HttpMethod.POST, "/orders", "A#create"));
        assertEquals("A#one", router.match(HttpMethod.HEAD, "/users/7").orElseThrow().route().source());
        assertEquals("A#health", router.match(HttpMethod.HEAD, "/health").orElseThrow().route().source());
        assertTrue(router.match(HttpMethod.HEAD, "/orders").isEmpty());
        assertTrue(router.match(HttpMethod.GET, "/orders").isEmpty());
    }

    @Test
    void listsTheMethodsOfAPathInTheOrderDeclared() {
        Router router = new Router();
        router.add(route(HttpMethod.PUT, "/orders/{id}", "A#put"));
        router.add(route(HttpMethod.GET, "/orders/latest", "A#latest"));
        router.add(route(HttpMethod.DELETE, "/orders/{id}", "A#delete"));
        assertEquals(List.of(HttpMethod.PUT, HttpMethod.GET, HttpMethod.DELETE), router.methodsFor("/orders/latest"));
        assertEquals(List.of(HttpMethod.PUT, HttpMethod.DELETE), router.methodsFor("/orders/7"));
        assertEquals(List.of(), router.methodsFor("/orders"));
    }

    @Test
    void keepsLiteralSegmentsOfRoutesWithParametersExact() {
        Router router = new Router();
        router.add(route(HttpMethod.GET, "/files/{name}/raw", "A#raw"));
        assertTrue(router.match(HttpMethod.GET, "/files/a/ra").isEmpty());
        assertTrue(router.match(HttpMethod.GET, "/files/a/rawer").isEmpty());
        assertEquals("a b", router.match(HttpMethod.GET, "/files/a b/raw").orElseThrow().params().get("name"));
    }

    @Test
    void refusesTheSameShapeOnlyForTheSameMethod() {
        Router router = new Router();
        router.add(route(HttpMethod.GET, "/users/{id}", "A#get"));
        router.add(route(HttpMethod.DELETE, "/users/{userId}", "A#delete"));
        assertEquals("A#delete", router.match(HttpMethod.DELETE, "/users/1").orElseThrow().route().source());
    }

    @Test
    void routesStartingWithAParameterLoseToALiteralFirstSegmentButStillMatch() {
        Router router = new Router();
        router.add(route(HttpMethod.GET, "/{tenant}/users/{id}", "A#tenantUser"));
        router.add(route(HttpMethod.GET, "/{tenant}/orders/{id}", "A#tenantOrder"));
        router.add(route(HttpMethod.GET, "/admin/users/{id}", "A#admin"));
        router.add(route(HttpMethod.GET, "/admin/{area}/settings", "A#area"));
        assertEquals("A#admin", router.match(HttpMethod.GET, "/admin/users/1").orElseThrow().route().source());
        assertEquals("A#area", router.match(HttpMethod.GET, "/admin/billing/settings").orElseThrow().route().source());
        assertEquals("A#tenantUser", router.match(HttpMethod.GET, "/acme/users/1").orElseThrow().route().source());
        // Routes under "admin" exist but none fits, so one starting with a parameter does.
        var fallback = router.match(HttpMethod.GET, "/admin/orders/7").orElseThrow();
        assertEquals("A#tenantOrder", fallback.route().source());
        assertEquals(Map.of("tenant", "admin", "id", "7"), fallback.params());
        assertTrue(router.match(HttpMethod.GET, "/admin/billing/other").isEmpty());
    }

    @Test
    void findsRoutesAmongManyFirstSegments() {
        Router router = new Router();
        for (int i = 0; i < 300; i++) {
            router.add(route(HttpMethod.GET, "/r" + i + "/{id}", "A#" + i));
        }
        for (int i = 0; i < 300; i++) {
            var match = router.match(HttpMethod.GET, "/r" + i + "/x").orElseThrow();
            assertEquals("A#" + i, match.route().source());
        }
        assertTrue(router.match(HttpMethod.GET, "/r300/x").isEmpty());
        assertTrue(router.match(HttpMethod.GET, "/r/x").isEmpty());
        assertTrue(router.match(HttpMethod.GET, "/r10x/x").isEmpty());
        assertTrue(router.match(HttpMethod.GET, "/a/x").isEmpty());
        assertTrue(router.match(HttpMethod.GET, "/zzz/x").isEmpty());
    }
}
