package dev.blackmarlin.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.ops.app.Audited;
import dev.blackmarlin.ops.app.OpsTestModule;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestUser;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;

/** Profiles, pinned virtual threads and thread dumps. */
@SuppressWarnings("unchecked")
class OpsActionsTest {

    private static final String TOKEN = "test-only-ops-token-0123456789abcdef";

    private static TestClient ops(TestApp app) {
        return app.client().anonymous().withHeader("Authorization", "Bearer " + TOKEN);
    }

    /** Waits for the profile to finish, keeping a CPU busy meanwhile so there's something to sample. */
    private static Map<String, Object> awaitProfile(TestClient ops, String id) throws InterruptedException {
        long until = System.currentTimeMillis() + 30_000;
        double sink = 0;
        while (System.currentTimeMillis() < until) {
            for (int i = 0; i < 2_000_000; i++) {
                sink += Math.sqrt(i) * Math.sin(i);
            }
            Map<String, Object> list = (Map<String, Object>) ops.get("/_marlin/ops/api/profiles").json();
            for (Map<String, Object> p : (List<Map<String, Object>>) list.get("profiles")) {
                if (p.get("id").equals(id) && (p.get("state").equals("done") || p.get("state").equals("failed"))) {
                    return p;
                }
            }
            Thread.sleep(sink > 0 ? 50 : 51);
        }
        throw new AssertionError("the profile didn't finish");
    }

    @Test
    void aProfileRecordsHotMethodsAndLeavesSecretsOut() throws Exception {
        try (TestApp app = TestApp.start(OpsTestModule.class)) {
            TestClient ops = ops(app);
            assertEquals(400, ops.post("/_marlin/ops/api/profile?seconds=0", "").status());
            assertEquals(400, ops.post("/_marlin/ops/api/profile?seconds=600", "").status());
            assertEquals(400, ops.post("/_marlin/ops/api/profile?seconds=soon", "").status());

            TestResponse started = ops.post("/_marlin/ops/api/profile?seconds=2", "");
            assertEquals(202, started.status(), started.body());
            String id = (String) ((Map<String, Object>) started.json()).get("id");
            TestResponse again = ops.post("/_marlin/ops/api/profile?seconds=2", "");
            assertEquals(409, again.status());
            assertTrue(again.body().contains("already recording"), again.body());

            Map<String, Object> done = awaitProfile(ops, id);
            assertEquals("done", done.get("state"), done.toString());
            assertTrue(((Number) done.get("samples")).longValue() > 0, done.toString());
            List<Map<String, Object>> hottest = (List<Map<String, Object>>) done.get("hottest");
            assertFalse(hottest.isEmpty());
            assertTrue(((Number) done.get("fileBytes")).longValue() > 0);

            TestResponse file = ops.get("/_marlin/ops/api/profile/file?id=" + id);
            assertEquals(200, file.status());
            assertTrue(file.header("Content-Disposition").orElseThrow().contains(".jfr"));
            assertEquals(404, ops.get("/_marlin/ops/api/profile/file?id=999").status());

            Path recorded = app.get(OpsProfiler.class).file(id).orElseThrow();
            Set<String> types = new HashSet<>();
            try (RecordingFile in = new RecordingFile(recorded)) {
                while (in.hasMoreEvents()) {
                    types.add(in.readEvent().getEventType().getName());
                }
            }
            assertTrue(types.contains("jdk.ExecutionSample"), types.toString());
            for (String secret : OpsProfiler.LEFT_OUT) {
                assertFalse(types.contains(secret), secret + " can hold secrets and must not be recorded");
            }
            assertTrue(app.get(Audited.class).events.stream().anyMatch(e -> e.action().equals("ops.profile")));
        }
    }

    @Test
    void arrayTypesReadAsJava() {
        assertEquals("int[]", OpsProfiler.typeName("[I"));
        assertEquals("java.lang.String[][]", OpsProfiler.typeName("[[Ljava.lang.String;"));
        assertEquals("java.util.ArrayList", OpsProfiler.typeName("java.util.ArrayList"));
    }

    @Test
    void actionsNeedOpsActNotJustOpsView() {
        try (TestApp app = TestApp.start(OpsTestModule.class)) {
            TestClient viewer = app.client().as(TestUser.of("sre").permissions("ops:view"));
            assertEquals(200, viewer.get("/_marlin/ops/api/profiles").status());
            assertEquals(403, viewer.post("/_marlin/ops/api/profile?seconds=1", "").status());
            assertEquals(403, viewer.post("/_marlin/ops/api/thread-dump", "").status());
            assertEquals(401, app.client().anonymous().post("/_marlin/ops/api/thread-dump", "").status());
            TestClient actor = app.client().as(TestUser.of("lead").permissions("ops:view", "ops:act"));
            assertEquals(200, actor.post("/_marlin/ops/api/thread-dump", "").status());
        }
    }

    @Test
    void aThreadDumpCountsVirtualThreadsAndGroupsStacks() throws Exception {
        try (TestApp app = TestApp.start(OpsTestModule.class)) {
            TestClient ops = ops(app);
            assertEquals(404, ops.get("/_marlin/ops/api/thread-dump/file").status());
            List<Thread> sleepers = new java.util.ArrayList<>();
            for (int i = 0; i < 5; i++) {
                sleepers.add(Thread.ofVirtual().name("sleeper").start(() -> {
                    try {
                        Thread.sleep(30_000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            try {
                Map<String, Object> dump = (Map<String, Object>) ops.post("/_marlin/ops/api/thread-dump", "").json();
                assertTrue(((Number) dump.get("virtual")).intValue() >= 5, dump.toString());
                assertTrue(((Map<String, Object>) dump.get("states")).containsKey("TIMED_WAITING"), dump.toString());
                Map<String, Object> top = ((List<Map<String, Object>>) dump.get("stacks")).stream()
                    .filter(s -> ((List<String>) s.get("names")).contains("sleeper")).findFirst().orElseThrow();
                assertTrue(((Number) top.get("count")).intValue() >= 5, top.toString());
                assertTrue(((List<String>) top.get("frames")).stream().noneMatch(f -> f.startsWith("java.base/")), "module prefixes are dropped");

                TestResponse file = ops.get("/_marlin/ops/api/thread-dump/file");
                assertEquals(200, file.status());
                assertTrue(file.body().contains("\"threadDump\""));
                assertTrue(app.get(Audited.class).events.stream().anyMatch(e -> e.action().equals("ops.thread-dump")));
            } finally {
                sleepers.forEach(Thread::interrupt);
            }
        }
    }

    /** Blocking inside a class initializer still pins a virtual thread on JDK 25. */
    static final class SlowToLoad {
        static {
            try {
                Thread.sleep(60);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        static void touch() {
        }
    }

    @Test
    void pinnedVirtualThreadsAreCountedWithTheirStack() throws Exception {
        try (TestApp app = TestApp.start(OpsTestModule.class)) {
            Thread.sleep(500);
            Thread.ofVirtual().start(SlowToLoad::touch).join();
            long until = System.currentTimeMillis() + 10_000;
            Map<String, Object> pinned = Map.of();
            while (System.currentTimeMillis() < until) {
                Map<String, Object> snapshot = (Map<String, Object>) ops(app).get("/_marlin/ops/api/snapshot").json();
                pinned = (Map<String, Object>) snapshot.get("pinned");
                if (((Number) pinned.get("count")).intValue() > 0) {
                    break;
                }
                Thread.sleep(200);
            }
            assertEquals(1, ((Number) pinned.get("count")).intValue(), pinned.toString());
            Map<String, Object> stack = ((List<Map<String, Object>>) pinned.get("stacks")).getFirst();
            assertTrue(((List<String>) stack.get("frames")).stream().anyMatch(f -> f.contains("SlowToLoad")), stack.toString());
            assertTrue(ops(app).get("/_marlin/ops/metrics").body().contains("jvm_threads_virtual_pinned_total 1"));
        }
    }
}
