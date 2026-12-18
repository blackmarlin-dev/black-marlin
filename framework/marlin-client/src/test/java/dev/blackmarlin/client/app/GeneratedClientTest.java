package dev.blackmarlin.client.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.testing.StubServer;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** A generated @HttpClient, injected into a controller and called through a running app. */
class GeneratedClientTest {

    private final StubServer github = StubServer.start();
    private final StubServer internal = StubServer.start();
    private final TestApp app = TestApp.builder(AppModule.class)
        .property("marlin.clients.github.url", github.url())
        .property("marlin.clients.internal.url", internal.url())
        .property("marlin.dev.enabled", "true")
        .start();

    @AfterEach
    void stop() {
        app.close();
        github.close();
        internal.close();
    }

    @Test
    void theControllerCallsTheServiceThroughTheGeneratedClient() {
        github.on("GET", "/repos/{owner}/{repo}").reply(200, Map.of("name", "hello-world", "stars", 42));

        TestResponse response = app.client().withHeader("X-Request-Id", "req-123").get("/stars/octocat/hello-world");

        assertEquals(200, response.status(), response.body());
        assertEquals(Map.of("repo", "hello-world", "stars", 42L), response.json());
        assertEquals("/repos/octocat/hello-world", github.lastRequest().path());
        assertEquals("req-123", github.lastRequest().header("X-Request-Id").orElseThrow(), "the request id goes along");
        assertTrue(github.lastRequest().header("Authorization").isEmpty());
    }

    @Test
    void notFoundBecomesEmpty() {
        github.on("GET", "/repos/{owner}/{repo}").reply(404);

        TestResponse response = app.client().get("/stars/octocat/gone");

        assertEquals(404, response.status());
        assertTrue(response.body().contains("No repository octocat/gone."), response.body());
    }

    @Test
    void aFailedCallAnswersBadGateway() {
        github.on("GET", "/repos/{owner}/{repo}").reply(500, Map.of("error", "boom"));

        TestResponse response = app.client().get("/stars/strict/octocat/hello-world");

        assertEquals(502, response.status(), response.body());
        assertEquals(1, github.requests().size(), "marlin.clients.github.retries is 0 in application-test.yml");
    }

    @Test
    void promisesRunTheCallWithTheRequest() {
        github.on("GET", "/users/{user}/repos").reply(200, List.of(Map.of("name", "a", "stars", 1), Map.of("name", "b", "stars", 2)));

        TestResponse response = app.client().withHeader("X-Request-Id", "req-9").get("/stars/totals/octocat");

        assertEquals(Map.of("repos", 2L, "stars", 3L), response.json());
        assertEquals("100", github.lastRequest().queryParam("per_page").orElseThrow());
        assertEquals("req-9", github.lastRequest().header("X-Request-Id").orElseThrow());
    }

    @Test
    void forwardAuthorizationSendsTheCallersToken() {
        internal.on("GET", "/whoami").replyText(200, "ann", "text/plain");

        app.client().withHeader("Authorization", "Bearer callers-token").get("/stars/whoami");

        assertEquals("Bearer callers-token", internal.lastRequest().header("Authorization").orElseThrow());
    }

    @Test
    @SuppressWarnings("unchecked")
    void callsShowInTheDevUiTimeline() {
        github.on("GET", "/repos/{owner}/{repo}").reply(200, Map.of("name", "x", "stars", 1));

        app.client().get("/stars/octocat/x?token=secret");

        Map<String, Object> page = (Map<String, Object>) app.client().get("/_marlin/api/queries").json();
        Map<String, Object> request = ((List<Map<String, Object>>) page.get("requests")).getFirst();
        assertEquals(1L, request.get("callCount"));
        Map<String, Object> call = ((List<Map<String, Object>>) request.get("calls")).getFirst();
        assertEquals("GET", call.get("method"));
        assertEquals(github.url() + "/repos/octocat/x", call.get("target"));
        assertEquals(200L, call.get("status"));
        assertEquals(false, call.get("failed"));
    }
}
