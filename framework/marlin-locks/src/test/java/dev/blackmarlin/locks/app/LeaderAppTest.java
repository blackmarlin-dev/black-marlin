package dev.blackmarlin.locks.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.testing.TestApp;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Leader methods registered by the generated wiring, run by a started app. */
class LeaderAppTest {

    @Test
    void theLeaderRunsOnceTheAppStartsAndStopsWithIt() throws Exception {
        Feed feed;
        try (TestApp app = TestApp.builder(AppModule.class).property("marlin.leaders.enabled", "true").start()) {
            feed = app.get(Feed.class);
            long until = System.currentTimeMillis() + 5000;
            while (feed.reads.get() < 3 && System.currentTimeMillis() < until) {
                Thread.sleep(10);
            }
            assertTrue(feed.reads.get() >= 3, "the leader ran");
        }
        int after = feed.reads.get();
        Thread.sleep(100);
        assertEquals(after, feed.reads.get(), "stopped with the app");
    }

    @Test
    void leadersDontRunInTestsUnlessTurnedOn() throws Exception {
        try (TestApp app = TestApp.start(AppModule.class)) {
            Thread.sleep(200);
            assertEquals(0, app.get(Feed.class).reads.get());
        }
    }

    @Test
    void aLeaderWithoutLocksSaysHowToAddThem() {
        Exception e = assertThrows(Exception.class, () -> TestApp.start(NoLocksModule.class).close());
        String message = String.valueOf(e.getMessage()) + (e.getCause() == null ? "" : e.getCause().getMessage());
        assertTrue(message.contains("Feed#read is the @Leader of inventory:warehouse-feed, but no module provides Locks."
            + " Run marlin add locks"), message);
    }

    @Test
    @SuppressWarnings("unchecked")
    void theDevUiListsLeadersAndHeldLocks() throws Exception {
        try (TestApp app = TestApp.builder(AppModule.class).property("marlin.dev.enabled", "true")
                .property("marlin.leaders.enabled", "true").start()) {
            Feed feed = app.get(Feed.class);
            long until = System.currentTimeMillis() + 5000;
            while (feed.reads.get() < 1 && System.currentTimeMillis() < until) {
                Thread.sleep(10);
            }
            Map<String, Object> page = (Map<String, Object>) app.client().get("/_marlin/api/locks").json();
            assertEquals("MemoryLocks", page.get("store"));
            List<Map<String, Object>> leaders = (List<Map<String, Object>>) page.get("leaders");
            assertEquals("inventory:warehouse-feed", leaders.getFirst().get("name"));
            assertEquals("Feed#read", leaders.getFirst().get("source"));
            assertEquals("leading", leaders.getFirst().get("state"));
            Map<String, Object> holder = (Map<String, Object>) leaders.getFirst().get("holder");
            assertEquals(true, holder.get("here"));
            List<Map<String, Object>> held = (List<Map<String, Object>>) page.get("held");
            assertEquals("inventory:warehouse-feed", held.getFirst().get("name"));
        }
    }
}
