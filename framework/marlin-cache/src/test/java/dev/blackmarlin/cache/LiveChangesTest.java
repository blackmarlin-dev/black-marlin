package dev.blackmarlin.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.blackmarlin.cache.app.Catalogue;
import dev.blackmarlin.cache.app.LiveTestModule;
import dev.blackmarlin.cache.app.StockController.NewItem;
import dev.blackmarlin.core.http.LiveChanges;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestEvents;
import dev.blackmarlin.testing.TestUser;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The changes stream tells clients' caches what changed, by tag and path, as far as each caller may see (ADR 0043). */
class LiveChangesTest {

    private static TestApp start() {
        return TestApp.builder(LiveTestModule.class).property(LiveChanges.ENABLED, "true").start();
    }

    /** Until the stream's handler has run, a change isn't heard: tests wait for it. */
    private static void listening(TestApp app, int streams) throws InterruptedException {
        LiveChanges live = app.get(LiveChanges.class);
        for (int i = 0; i < 200 && live.listening() < streams; i++) {
            Thread.sleep(10);
        }
        assertEquals(streams, live.listening());
    }

    private static Map<?, ?> change(TestEvents events) {
        TestEvents.Event event = events.next("changes");
        return (Map<?, ?>) event.json();
    }

    @Test
    void aChangeThatSucceededIsSentWithItsPathAndTags() throws Exception {
        try (TestApp app = start(); TestEvents events = app.client().events(LiveChanges.PATH)) {
            assertEquals(200, events.status());
            listening(app, 1);

            assertEquals(400, app.client().post("/items", new NewItem(" ")).status());
            assertEquals(200, app.client().post("/items", new NewItem("boots")).status());
            // The failed change sent nothing, so the first change is the one that succeeded.
            assertEquals(Map.of("path", "/items", "tags", List.of("stock")), change(events));
        }
    }

    @Test
    void aCacheEvictionIsSentAsTheCachesName() throws Exception {
        try (TestApp app = start(); TestEvents events = app.client().events(LiveChanges.PATH)) {
            listening(app, 1);
            app.get(Catalogue.class).rename(1, "renamed");
            Map<?, ?> change = change(events);
            assertEquals(null, change.get("path"));
            assertEquals(List.of("products"), change.get("tags"));
        }
    }

    @Test
    void eachCallerHearsOnlyTheTagsAndPathsOfRoutesTheyMayCall() throws Exception {
        TestUser admin = TestUser.of("ada").roles("ADMIN");
        try (TestApp app = start();
             TestEvents anyone = app.client().events(LiveChanges.PATH);
             TestEvents admins = app.client().as(admin).events(LiveChanges.PATH)) {
            listening(app, 2);
            assertEquals(200, app.client().as(admin).post("/reports", null).status());
            assertEquals(Map.of("path", "/reports", "tags", List.of("reports")), change(admins));

            app.client().post("/items", new NewItem("boots"));
            // The report wasn't sent to the caller who can't read reports: their first change is the items.
            assertEquals(Map.of("path", "/items", "tags", List.of("stock")), change(anyone));
            assertEquals(Map.of("path", "/items", "tags", List.of("stock")), change(admins));
        }
    }

    @Test
    void eachTenantHearsOnlyItsOwnChanges() throws Exception {
        try (TestApp app = start();
             TestEvents acme = app.client().withHeader("X-Tenant", "acme").events(LiveChanges.PATH);
             TestEvents globex = app.client().withHeader("X-Tenant", "globex").events(LiveChanges.PATH)) {
            listening(app, 2);
            app.client().withHeader("X-Tenant", "acme").post("/items", new NewItem("boots"));
            app.client().withHeader("X-Tenant", "globex").post("/items", new NewItem("hats"));
            assertEquals(Map.of("path", "/items", "tags", List.of("stock")), change(acme));
            assertEquals(Map.of("path", "/items", "tags", List.of("stock")), change(globex));
            assertThrows(AssertionError.class, () -> acme.next(Duration.ofMillis(300)), "acme heard globex's change");
        }
    }

    @Test
    void theStreamIsOffUnlessTurnedOn() throws Exception {
        try (TestApp app = TestApp.start(LiveTestModule.class)) {
            assertEquals(404, app.client().get(LiveChanges.PATH).status());
        }
    }
}
