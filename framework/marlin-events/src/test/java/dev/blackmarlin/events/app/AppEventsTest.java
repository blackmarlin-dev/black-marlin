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
            assertTrue(e.getMessage().startsWith("Ping was emitted 16 events deep: a listener emits an event whose listeners"
                + " emit it again. Break the cycle"), e.getMessage());
        }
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
