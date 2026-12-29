package dev.blackmarlin.events.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.tracing.TraceContext;
import dev.blackmarlin.events.AppEvents;
import dev.blackmarlin.events.ListenerException;
import dev.blackmarlin.testing.TestApp;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** @OnEvent methods registered by the generated wiring, run by AppEvents in a started app (ADR 0089). */
class AppEventsTest {

    @Test
    void listenersRunInOrderBeforeEmitReturnsAndAFamilyListenerTakesEach() throws Exception {
        try (TestApp app = TestApp.start(AppModule.class)) {
            Listeners listeners = app.get(Listeners.class);
            app.get(AppEvents.class).emit(new OrderEvent.Placed("7"));
            assertEquals(List.of("first 7", "family Placed", "mail 7", "second 7"), listeners.ran,
                "lowest order first, then by name; mail ran at once, outside a transaction");
            listeners.ran.clear();
            app.get(AppEvents.class).emit(new OrderEvent.Cancelled("8", "late"));
            assertEquals(List.of("family Cancelled", "refund 8"), listeners.ran);
        }
    }

    @Test
    void afterCommitWaitsForTheCommitAndNeverRunsOnARollback() throws Exception {
        try (TestApp app = TestApp.start(AppModule.class)) {
            Listeners listeners = app.get(Listeners.class);
            AppEvents events = app.get(AppEvents.class);
            FakeTransactions tx = app.get(FakeTransactions.class);
            tx.inTransaction(() -> {
                events.emit(new OrderEvent.Placed("7"));
                assertTrue(!listeners.ran.contains("mail 7"), "not before the commit");
                return null;
            });
            assertTrue(listeners.ran.contains("mail 7"), "after it");
            listeners.ran.clear();
            assertThrows(IllegalStateException.class, () -> tx.inTransaction(() -> {
                events.emit(new OrderEvent.Placed("9"));
                throw new IllegalStateException("rolled back");
            }));
            assertTrue(listeners.ran.contains("first 9") && !listeners.ran.contains("mail 9"), String.valueOf(listeners.ran));
        }
    }

    @Test
    void anAsyncListenerRunsOnAVirtualThreadInTheEmittersTraceAndItsFailureStaysThere() throws Exception {
        try (TestApp app = TestApp.start(AppModule.class)) {
            Listeners listeners = app.get(Listeners.class);
            TraceContext trace = TraceContext.start();
            TraceContext.runIn(trace, () -> {
                app.get(AppEvents.class).emit(new OrderEvent.Placed("7"));   // its exception doesn't come out here
                return null;
            });
            assertTrue(listeners.asyncRan.await(5, TimeUnit.SECONDS));
            assertEquals("virtual", listeners.asyncThread);
            assertEquals(trace.traceId(), listeners.asyncTrace);
        }
    }

    @Test
    void whatANowListenerThrowsComesOutOfEmit() throws Exception {
        try (TestApp app = TestApp.start(AppModule.class)) {
            AppEvents events = app.get(AppEvents.class);
            var unchecked = assertThrows(IllegalArgumentException.class, () -> events.emit(new OrderEvent.Cancelled("8", "unchecked")));
            assertEquals("no refund for 8", unchecked.getMessage(), "as thrown, so status mappings still apply");
            var checked = assertThrows(ListenerException.class, () -> events.emit(new OrderEvent.Cancelled("8", "checked")));
            assertEquals("Listeners#refund failed on Cancelled: the bank is unreachable", checked.getMessage());
            assertInstanceOf(IOException.class, checked.getCause());
        }
    }

    @Test
    void aCycleStopsAndSaysSo() throws Exception {
        try (TestApp app = TestApp.start(AppModule.class)) {
            var e = assertThrows(IllegalStateException.class, () -> app.get(AppEvents.class).emit(new Ping(0)));
            assertEquals("Ping was emitted 16 events deep: a listener emits an event whose listeners emit it again:"
                + " Ping → Listeners#pong, then Ping again. Break the cycle, such as by emitting a different event, or by"
                + " checking whether the work is done already.", e.getMessage());
        }
    }

    @Test
    void theDevUiSeesEachTypeItsListenersTheRecentEmitsAndTheFailures() throws Exception {
        try (TestApp app = TestApp.builder(AppModule.class).property("marlin.dev.enabled", "true").start()) {
            Listeners listeners = app.get(Listeners.class);
            AppEvents events = app.get(AppEvents.class);
            events.emit(new OrderEvent.Placed("7"));
            assertTrue(listeners.asyncRan.await(5, TimeUnit.SECONDS));
            events.emit(new OrderEvent.Cancelled("8", "late"));
            Map<?, ?> body = (Map<?, ?>) waitFor(() -> app.client().get("/_marlin/api/app-events").json(),
                b -> !((List<?>) ((Map<?, ?>) b).get("failures")).isEmpty());
            assertEquals(50L, body.get("kept"));
            List<?> types = (List<?>) body.get("types");
            assertEquals(List.of("Cancelled", "OrderEvent", "Ping", "Placed"),
                types.stream().map(t -> ((Map<?, ?>) t).get("name")).toList());
            Map<?, ?> placed = (Map<?, ?>) types.get(3);
            assertEquals(1, ((Number) placed.get("emitted")).intValue());
            Map<?, ?> stats = ((List<?>) placed.get("listeners")).stream().map(l -> (Map<?, ?>) l)
                .filter(l -> l.get("source").equals("Listeners#stats")).findFirst().orElseThrow();
            assertEquals(true, stats.get("async"));
            assertEquals(1, ((Number) stats.get("failures")).intValue());
            assertEquals(2, ((Number) ((Map<?, ?>) types.get(1)).get("emitted")).intValue(), "the family counts both");
            List<?> recent = (List<?>) body.get("recent");
            assertEquals(List.of("Cancelled", "Placed"), recent.stream().map(r -> ((Map<?, ?>) r).get("name")).toList(),
                "newest first");
            assertEquals("Placed[id=7]", ((Map<?, ?>) recent.get(1)).get("event"));
            Map<?, ?> failure = (Map<?, ?>) ((List<?>) body.get("failures")).getFirst();
            assertEquals("Listeners#stats", failure.get("source"));
            assertEquals("async", failure.get("how"));
            assertEquals("IllegalStateException: stats are down", failure.get("error"));
        }
    }

    @Test
    void withoutTheDevUiNothingIsKept() throws Exception {
        try (TestApp app = TestApp.start(AppModule.class)) {
            app.get(AppEvents.class).emit(new OrderEvent.Cancelled("8", "late"));
            assertEquals(List.of(), app.get(AppEvents.class).describe().get("recent"));
            assertEquals(404, app.client().get("/_marlin/api/app-events").status());
        }
    }

    private static Object waitFor(java.util.function.Supplier<Object> read, java.util.function.Predicate<Object> done)
        throws InterruptedException {
        Object value = read.get();
        for (int i = 0; i < 50 && !done.test(value); i++) {
            Thread.sleep(100);
            value = read.get();
        }
        return value;
    }

    @Test
    void aRecordingKeepsWhatWasEmitted() throws Exception {
        try (TestApp app = TestApp.start(AppModule.class)) {
            AppEvents events = app.get(AppEvents.class);
            try (AppEvents.Recording seen = events.record()) {
                events.emit(new OrderEvent.Placed("7"));
                events.emit(new OrderEvent.Cancelled("7", "late"));
                assertEquals(List.of(new OrderEvent.Placed("7")), seen.of(OrderEvent.Placed.class));
                assertEquals(2, seen.of(OrderEvent.class).size());
            }
        }
    }

    @Test
    void theListenersAreListedInTheOrderTheyRun() throws Exception {
        try (TestApp app = TestApp.start(AppModule.class)) {
            List<String> sources = app.get(AppEvents.class).listeners().stream().map(AppEvents.Definition::source).toList();
            assertEquals(List.of("Listeners#first", "Listeners#family", "Listeners#mail", "Listeners#pong", "Listeners#refund",
                "Listeners#stats", "Listeners#second"), sources);
        }
    }
}
