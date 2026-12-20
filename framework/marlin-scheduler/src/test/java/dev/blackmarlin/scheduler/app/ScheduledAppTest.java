package dev.blackmarlin.scheduler.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Jobs declared with annotations, registered by the generated wiring, run by a started app. */
class ScheduledAppTest {

    @Test
    void jobsRunOnceTheAppStarts() throws Exception {
        try (TestApp app = TestApp.builder(AppModule.class).property("marlin.scheduler.enabled", "true").start()) {
            Cleanup cleanup = app.get(Cleanup.class);
            long deadline = System.currentTimeMillis() + 5000;
            while (cleanup.runs.size() < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(cleanup.runs.size() >= 2, "sweep ran: " + cleanup.runs);
            assertEquals("Cleanup.sweep", cleanup.runs.getFirst().name());
            assertFalse(cleanup.runs.getFirst().manual());
        }
    }

    @Test
    void jobsDontRunInTestsUnlessTurnedOn() throws Exception {
        try (TestApp app = TestApp.start(AppModule.class)) {
            Thread.sleep(300);
            assertEquals(0, app.get(Cleanup.class).runs.size());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void theDevUiListsJobsAndStartsThem() throws Exception {
        try (TestApp app = TestApp.builder(AppModule.class).property("marlin.dev.enabled", "true").start()) {
            Map<String, Object> page = (Map<String, Object>) app.client().get("/_marlin/api/jobs").json();
            assertEquals(false, page.get("enabled"), "off in the test profile");
            List<Map<String, Object>> jobs = (List<Map<String, Object>>) page.get("jobs");
            assertEquals(List.of("Cleanup.sweep", "nightly-report"), jobs.stream().map(j -> j.get("name")).toList());
            assertEquals("every 100ms", jobs.get(0).get("schedule"));
            assertEquals("0 0 3 * * * (Europe/Paris) and every 7 days at 18:30 (Europe/Paris)", jobs.get(1).get("schedule"));

            assertEquals(403, app.client().post("/_marlin/api/jobs/run?name=Cleanup.sweep", null).status(),
                "another site's page can't start jobs");
            TestResponse started = app.client().withHeader("X-Marlin-Dev", "1").post("/_marlin/api/jobs/run?name=Cleanup.sweep", null);
            assertEquals(202, started.status(), started.body());
            assertEquals(404, app.client().withHeader("X-Marlin-Dev", "1").post("/_marlin/api/jobs/run?name=nope", null).status());

            Cleanup cleanup = app.get(Cleanup.class);
            long deadline = System.currentTimeMillis() + 5000;
            while (cleanup.runs.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(cleanup.runs.getFirst().manual());
        }
    }
}
