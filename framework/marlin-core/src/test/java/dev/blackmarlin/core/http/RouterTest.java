package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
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
}
