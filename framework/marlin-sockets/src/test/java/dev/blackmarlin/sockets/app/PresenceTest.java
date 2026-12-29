package dev.blackmarlin.sockets.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.spi.Broadcast;
import dev.blackmarlin.sockets.Sockets;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestSocket;
import dev.blackmarlin.testing.TestUser;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Presence on @Presence sockets (ADR 0096), tracing and the Dev UI's data (ADR 0069, phase 2). */
class PresenceTest {

    private static final TestUser ADA = TestUser.of("ada");
    private static final TestUser BOB = TestUser.of("bob");

    private static TestApp start(String grace) {
        return TestApp.builder(AppModule.class).property("marlin.sockets.presence.grace", grace).start();
    }

    private static List<String> subjects(TestSocket.Message state) {
        return ((List<?>) ((Map<?, ?>) state.data()).get("members")).stream()
            .map(m -> (String) ((Map<?, ?>) m).get("subject")).toList();
    }

    @Test
    void membersAreAccountsJoiningAndLeavingOnce() {
        try (TestApp app = start("0s");
             TestSocket bob = app.client().as(BOB).socket("/room?topic=java")) {
            TestSocket.Message state = bob.next("presence.state");
            assertEquals("topic:java", ((Map<?, ?>) state.data()).get("room"));
            assertEquals(List.of("bob"), subjects(state));

            TestSocket ada = app.client().as(ADA).socket("/room?topic=java");
            assertEquals(List.of("bob", "ada"), subjects(ada.next("presence.state")));
            Map<?, ?> joined = (Map<?, ?>) bob.next("presence.joined").data();
            assertEquals("ada", joined.get("subject"));
            assertEquals("online", joined.get("status"));
            assertEquals("topic:java", joined.get("room"));

            // A second tab is the same member: nobody is told.
            TestSocket adaAgain = app.client().as(ADA).socket("/room?topic=java");
            adaAgain.next("presence.state");
            adaAgain.send("members", null);
            assertEquals(List.of("bob:online:1", "ada:online:2"), adaAgain.next("members").data());
            adaAgain.close();
            // The close reaches the server on its own time: ask until it has.
            eventually(() -> {
                bob.send("members", null);
                return List.of("bob:online:1", "ada:online:1").equals(bob.next("members").data());
            });

            ada.close();
            assertEquals(Map.of("room", "topic:java", "subject", "ada"), bob.next("presence.left").data());
            Sockets sockets = app.get(Sockets.class);
            assertEquals(List.of("bob"), sockets.members("topic:java").stream().map(Sockets.Member::subject).toList());
            assertTrue(sockets.online("bob"));
            assertEquals(false, sockets.online("ada"));
            eventually(() -> app.get(RoomSocket.class).offline.contains("ada"));
        }
    }

    @Test
    void aStatusIsTheAccountsAndChecked() {
        try (TestApp app = start("0s");
             TestSocket bob = app.client().as(BOB).socket("/room?topic=java");
             TestSocket ada = app.client().as(ADA).socket("/room?topic=java")) {
            // waitFor skips what comes first: bob's presence.state.
            assertEquals("ada", ((Map<?, ?>) bob.waitFor("presence.joined").data()).get("subject"));
            ada.next("presence.state");

            ada.send("presence.status", Map.of("status", "away"));
            assertEquals(Map.of("room", "topic:java", "subject", "ada", "status", "away"), bob.next("presence.status").data());
            assertEquals("away", ((Map<?, ?>) ada.next("presence.status").data()).get("status"));

            ada.send("presence.status", Map.of("status", "asleep"));
            Map<?, ?> error = (Map<?, ?>) ada.next("error").data();
            assertEquals(400L, error.get("status"));
            assertEquals("presence.status", error.get("replyTo"));
            assertEquals("A status on /room is one of online, away, busy, not \"asleep\".", error.get("message"));

            ada.send("presence.joined", Map.of());
            assertEquals(404L, ((Map<?, ?>) ada.next("error").data()).get("status"));

            // From the server, and a new tab takes the account's status.
            ada.send("busy", null);
            assertEquals("busy", ((Map<?, ?>) bob.next("presence.status").data()).get("status"));
            ada.next("presence.status");
            try (TestSocket tab = app.client().as(ADA).socket("/room?topic=java")) {
                Map<?, ?> state = (Map<?, ?>) tab.next("presence.state").data();
                assertTrue(state.toString().contains("subject=ada, status=busy"), state.toString());
            }
            assertEquals(Optional.of("busy"), app.get(Sockets.class).status("ada"));
        }
    }

    @Test
    void aReloadWithinTheGraceIsntALeave() {
        try (TestApp app = start("1s");
             TestSocket bob = app.client().as(BOB).socket("/room?topic=java")) {
            bob.next("presence.state");
            TestSocket ada = app.client().as(ADA).socket("/room?topic=java");
            bob.next("presence.joined");
            ada.close();
            TestSocket back = app.client().as(ADA).socket("/room?topic=java");
            assertEquals(List.of("bob", "ada"), subjects(back.next("presence.state")));
            // Nothing for bob: the next thing he hears is his own answer.
            bob.send("members", null);
            assertEquals(List.of("bob:online:1", "ada:online:1"), bob.next("members").data());

            back.send("leave", null);
            assertEquals("ada", ((Map<?, ?>) bob.next("presence.left").data()).get("subject"));
            back.close();
        }
    }

    @Test
    void instancesShareTheirMembersAndForgetOneThatStopsTelling() {
        Broadcast shared = Broadcast.local();
        try (TestApp one = TestApp.builder(AppModule.class).property("marlin.sockets.presence.grace", "0s")
                 .property("marlin.sockets.ping-interval", "1s")
                 .configure(app -> app.container().register(Broadcast.class, shared)).start();
             TestApp two = TestApp.builder(AppModule.class).property("marlin.sockets.presence.grace", "0s")
                 .property("marlin.sockets.ping-interval", "1s")
                 .configure(app -> app.container().register(Broadcast.class, shared)).start();
             TestSocket bob = two.client().as(BOB).socket("/room?topic=java")) {
            bob.next("presence.state");
            TestSocket ada = one.client().as(ADA).socket("/room?topic=java");
            assertEquals(List.of("bob", "ada"), subjects(ada.next("presence.state")));
            assertEquals("ada", ((Map<?, ?>) bob.next("presence.joined").data()).get("subject"));
            assertTrue(two.get(Sockets.class).online("ada"));

            ada.send("presence.status", Map.of("status", "away"));
            assertEquals("away", ((Map<?, ?>) bob.next("presence.status").data()).get("status"));
            ada.close();
            assertEquals("ada", ((Map<?, ?>) bob.next("presence.left").data()).get("subject"));

            // An instance that crashed: it said carol was here, then went quiet.
            shared.publish("marlin.sockets.presence", Json.write(Map.of("kind", "snapshot", "instance", "crashed",
                "rooms", Map.of("topic:java", Map.of("carol", Map.of("since", 0, "connections", 1))),
                "statuses", Map.of("carol", Map.of("status", "online", "at", 0)))));
            assertEquals("carol", ((Map<?, ?>) bob.next("presence.joined").data()).get("subject"));
            // Forgotten after two ping intervals and a second.
            assertEquals("carol", ((Map<?, ?>) bob.next("presence.left").data()).get("subject"));
        }
    }

    @Test
    void eachMessageIsASpanInTheUpgradesTrace() {
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        try (TestApp app = start("0s");
             TestSocket ada = app.client().as(ADA).withHeader("traceparent", "00-" + traceId + "-00f067aa0ba902b7-01")
                 .socket("/room?topic=java")) {
            ada.next("presence.state");
            ada.send("trace", null);
            Map<?, ?> first = (Map<?, ?>) ada.next("trace").data();
            ada.send("trace", null);
            Map<?, ?> second = (Map<?, ?>) ada.next("trace").data();
            assertEquals(traceId, first.get("traceId"));
            assertEquals(traceId, second.get("traceId"));
            assertNotEquals(first.get("spanId"), second.get("spanId"));
        }
    }

    @Test
    void theDevUiSeesSocketsConnectionsRoomsAndMessages() {
        try (TestApp app = TestApp.builder(AppModule.class).property("marlin.dev.enabled", "true").start();
             TestSocket ada = app.client().as(ADA).socket("/room?topic=java")) {
            ada.next("presence.state");
            ada.send("members", null);
            ada.next("members");
            TestResponse response = app.client().get("/_marlin/api/sockets");
            assertEquals(200, response.status());
            Map<?, ?> body = (Map<?, ?>) Json.parse(response.body());
            Map<?, ?> room = ((List<?>) body.get("sockets")).stream().map(s -> (Map<?, ?>) s)
                .filter(s -> s.get("path").equals("/room")).findFirst().orElseThrow();
            assertEquals("signed in", room.get("access"));
            assertEquals(List.of("busy", "leave", "members", "trace"), room.get("messages"));
            assertEquals(List.of("said", "trace"), room.get("sends"));
            assertEquals(Map.of("statuses", List.of("online", "away", "busy")), room.get("presence"));
            Map<?, ?> connection = (Map<?, ?>) ((List<?>) body.get("connections")).getFirst();
            assertEquals("ada", connection.get("subject"));
            assertEquals(List.of("topic:java"), connection.get("rooms"));
            Map<?, ?> rooms = (Map<?, ?>) ((List<?>) body.get("rooms")).getFirst();
            assertEquals("topic:java", rooms.get("name"));
            assertEquals(1L, rooms.get("connections"));
            List<?> messages = (List<?>) body.get("messages");
            assertTrue(messages.stream().anyMatch(m -> "members".equals(((Map<?, ?>) m).get("type"))
                && "in".equals(((Map<?, ?>) m).get("direction"))), messages.toString());
        }
        try (TestApp app = TestApp.start(AppModule.class)) {
            assertEquals(404, app.client().get("/_marlin/api/sockets").status());
        }
    }

    private static void eventually(java.util.function.BooleanSupplier condition) {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Didn't happen within 5 seconds");
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
    }
}
