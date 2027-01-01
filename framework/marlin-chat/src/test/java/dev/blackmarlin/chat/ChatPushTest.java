package dev.blackmarlin.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import dev.blackmarlin.chat.app.AppModule;
import dev.blackmarlin.chat.app.RecordingPush;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestSocket;
import dev.blackmarlin.testing.TestUser;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Members with no open connection hear about new messages through {@link ChatPush} (ADR 0099, CH5). */
class ChatPushTest {

    private static final RecordingPush PUSH = AppModule.PUSH;
    private static TestApp app;

    @BeforeAll
    static void start() {
        app = TestApp.start(AppModule.class);
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    private static TestUser user(String name) {
        return TestUser.of(name + "-" + UUID.randomUUID().toString().substring(0, 8)).claim("tenant", "t-main");
    }

    private static UUID direct(TestUser me, TestUser them) {
        TestResponse response = app.client().as(me).post("/chat/conversations/direct", Map.of("with", them.subject()));
        assertEquals(200, response.status(), response.body());
        return response.json(Conversation.class).id();
    }

    private static UUID group(TestUser owner, String title, TestUser... members) {
        TestResponse response = app.client().as(owner).post("/chat/conversations",
            Map.of("title", title, "members", List.of(members).stream().map(TestUser::subject).toList()));
        assertEquals(201, response.status(), response.body());
        return response.json(Conversation.class).id();
    }

    private static ChatMessage send(TestUser user, UUID conversation, Map<String, Object> body) {
        TestResponse response = app.client().as(user).post("/chat/conversations/" + conversation + "/messages", body);
        assertEquals(201, response.status(), response.body());
        return response.json(ChatMessage.class);
    }

    @Test
    void aMemberWhoIsntConnectedHearsAboutADirectMessage() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        UUID id = direct(ada, bob);
        ChatMessage sent = send(ada, id, Map.of("clientId", "a-1", "text", "Are you coming tonight?"));

        List<ChatPushMessage> forBob = PUSH.messagesFor(bob.subject());
        assertEquals(1, forBob.size(), forBob.toString());
        ChatPushMessage push = forBob.getFirst();
        assertEquals(id, push.conversationId());
        assertEquals(Conversation.Kind.DIRECT, push.kind());
        assertNull(push.title(), "a direct conversation has no title");
        assertEquals(sent.id(), push.message().id());
        assertEquals("Are you coming tonight?", push.message().text());
        assertFalse(push.mention());
        assertEquals(Duration.ofSeconds(3), push.delay(), "marlin.chat.push-delay is 3s by default");
        assertTrue(PUSH.messagesFor(ada.subject()).isEmpty(), "the sender hears nothing");
    }

    @Test
    void aConnectedMemberGetsTheMessageOnItsSocketAndNoPush() throws Exception {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        TestUser cy = user("cy");
        UUID id = group(ada, "Five-a-side", bob, cy);
        try (TestSocket cySocket = app.client().as(cy).socket("/chat")) {
            ChatMessage sent = send(ada, id, Map.of("clientId", "a-1", "text", "Bob, bring the ball",
                "mentions", List.of(bob.subject())));
            assertEquals(sent.id(), cySocket.waitFor("message.new").data(ChatMessage.class).id());

            ChatPushMessage forBob = PUSH.messagesFor(bob.subject()).getFirst();
            assertEquals(Conversation.Kind.GROUP, forBob.kind());
            assertEquals("Five-a-side", forBob.title());
            assertTrue(forBob.mention(), "the message names bob");
            assertTrue(PUSH.messagesFor(cy.subject()).isEmpty(), "cy is connected");
        }
    }

    @Test
    void readingToTheEndSaysSoSoThePushesCanBeWithdrawn() throws Exception {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        UUID id = direct(ada, bob);
        send(ada, id, Map.of("clientId", "a-1", "text", "first"));
        ChatMessage last = send(ada, id, Map.of("clientId", "a-2", "text", "second"));
        assertEquals(2, PUSH.messagesFor(bob.subject()).size());

        try (TestSocket socket = app.client().as(bob).socket("/chat")) {
            socket.send("read", Map.of("conversationId", id, "seq", last.seq() - 1));
            socket.waitFor("conversation.read");
            assertTrue(PUSH.readsBy(bob.subject()).isEmpty(), "one message is still unread");
            socket.send("read", Map.of("conversationId", id, "seq", last.seq()));
            socket.waitFor("conversation.read");
        }
        // The socket hears conversation.read just before chat calls ChatPush.read.
        for (int i = 0; i < 50 && PUSH.readsBy(bob.subject()).isEmpty(); i++) {
            Thread.sleep(20);
        }
        assertEquals(List.of(id), PUSH.readsBy(bob.subject()));
    }
}
