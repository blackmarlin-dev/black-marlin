package dev.blackmarlin.queue.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.queue.Queues;
import dev.blackmarlin.testing.TestApp;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Workers declared with @Worker, registered by the generated wiring, run by a started app. */
class QueueAppTest {

    @Test
    void addedJobsAreWorkedOn() throws Exception {
        try (TestApp app = TestApp.start(AppModule.class)) {
            Signups signups = app.get(Signups.class);
            String id = signups.signUp("ada@example.com");
            assertEquals(id, signups.signUp("ada@example.com"), "the same id is queued once");

            assertTrue(app.get(Queues.class).awaitIdle(Duration.ofSeconds(5)));
            assertEquals(List.of("ada@example.com #1"), app.get(Mailer.class).sent);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void theDevUiListsQueuesAndRetriesFailedJobs() throws Exception {
        try (TestApp app = TestApp.builder(AppModule.class).property("marlin.dev.enabled", "true")
            .property("marlin.queues.emails.attempts", "1").start()) {
            Queues queues = app.get(Queues.class);
            String id = app.get(Signups.class).signUp("bounce@example.com");
            long deadline = System.currentTimeMillis() + 5000;
            while (queues.counts("emails").get(dev.blackmarlin.queue.QueueStore.State.FAILED) == 0
                && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }

            Map<String, Object> page = (Map<String, Object>) app.client().get("/_marlin/api/queues").json();
            assertEquals("InMemoryQueueStore", page.get("store"));
            Map<String, Object> emails = ((List<Map<String, Object>>) page.get("queues")).getFirst();
            assertEquals("emails", emails.get("name"));
            assertEquals("Mailer#send", emails.get("worker"));
            assertEquals(2, ((Number) emails.get("concurrency")).intValue());
            assertEquals(1, ((Number) ((Map<String, Object>) emails.get("counts")).get("failed")).intValue());

            Map<String, Object> failed = (Map<String, Object>) app.client().get("/_marlin/api/queues/jobs?queue=emails&state=failed").json();
            Map<String, Object> job = ((List<Map<String, Object>>) failed.get("jobs")).getFirst();
            assertEquals(id, job.get("id"));
            assertEquals("{\"to\":\"bounce@example.com\"}", job.get("payload"));
            assertTrue(((String) job.get("error")).contains("The mailbox bounce@example.com doesn't exist"));

            assertEquals(403, app.client().post("/_marlin/api/queues/retry?queue=emails&id=" + id, null).status(),
                "another site's page can't retry jobs");
            assertEquals(404, app.client().withHeader("X-Marlin-Dev", "1").post("/_marlin/api/queues/retry?queue=nope&id=x", null).status());
            assertEquals(202, app.client().withHeader("X-Marlin-Dev", "1").post("/_marlin/api/queues/retry?queue=emails&id=" + id, null).status());
            assertTrue(queues.awaitIdle(Duration.ofSeconds(5)));
            assertEquals(1L, queues.counts("emails").get(dev.blackmarlin.queue.QueueStore.State.FAILED), "it failed again");

            assertEquals(200, app.client().withHeader("X-Marlin-Dev", "1").post("/_marlin/api/queues/remove?queue=emails&id=" + id, null).status());
            assertEquals(0L, queues.counts("emails").get(dev.blackmarlin.queue.QueueStore.State.FAILED));
        }
    }
}
